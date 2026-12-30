package queue

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import neton.redis.RedisClient
import ingest.IngestBatch
import ingest.IngestCodec
import model.PulseEvent

/**
 * The ingest queue: one Redis list for work, one for retries, one for what could not be written.
 *
 * Redis rather than an in-process channel because ingest and persistence must survive each other.
 * The msgtrans endpoint accepts batches at connection speed; the database writes at database speed;
 * and a restart in between must not lose what was already acknowledged to a client.
 *
 * Delivery is at-least-once. A batch is acknowledged to the client only after event commit and dispatch to [WORK], and
 * a batch whose write fails goes back for another attempt rather than being dropped. Duplicates
 * are therefore expected, and are absorbed by the idempotent insert on `event_id`.
 */
class PulseQueue(
    private val redis: RedisClient,
    consumerId: String? = null,
    private val commitEvents: suspend (List<PulseEvent>) -> Unit = { error("Pulse persistence not bound") },
) {
    // Stable replica IDs own separate in-flight lists. Work and retry stay shared.
    // Unconfigured singletons keep their existing key, including crash recovery.
    private val processingKey = consumerId?.let {
        require(it.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) { "Invalid PULSE_CONSUMER_ID" }
        "$PROCESSING:$it"
    } ?: PROCESSING


    /**
     * One queued batch plus its delivery history. The payload is the raw client JSON, kept verbatim
     * so a dead-lettered batch can be inspected and replayed exactly as it arrived.
     */
    @Serializable
    data class Envelope(
        val payload: String,
        /** How many times persistence has been attempted and failed. */
        val attempts: Int = 0,
        /** epoch ms of first enqueue, so age can be reported without a separate index. */
        val firstSeenMs: Long = 0,
        /** Why the last attempt failed; only set once something has gone wrong. */
        val lastError: String? = null,
        /** Exact Redis value in PROCESSING; local acknowledgement token, never serialized. */
        @Transient val receipt: String = "",
        // Absent on legacy work and operator-replayed policy rejections.
        val eventsCommitted: Boolean = false,
    )

    // Both public transports use this boundary. Redis can lose even acknowledged
    // writes on promotion. Commit first, then dispatch audit and crash processing.
    suspend fun accept(batch: IngestBatch, payload: String, nowMs: Long) {
        commitEvents(IngestCodec.toRows(batch))
        enqueue(payload, nowMs, eventsCommitted = true)
    }

    internal suspend fun enqueue(payload: String, nowMs: Long, eventsCommitted: Boolean = false) {
        val raw = json.encodeToString(Envelope.serializer(), Envelope(payload, 0, nowMs, eventsCommitted = eventsCommitted))
        check(redis.evalToLong(ENQUEUE, listOf(WORK, COUNTER_ENQUEUED), listOf(raw)) == 1L) {
            "Unconfirmed Pulse enqueue"
        }
    }

    /** Take the next batch, preferring retries so a failing batch cannot be starved by new traffic. */
    suspend fun dequeue(): Envelope? {
        val raw = redis.lmove(RETRY, processingKey) ?: redis.lmove(WORK, processingKey) ?: return null
        return decode(raw)
    }

    /** One exclusive worker owns this slot. Never hand out a partial claim. */
    internal suspend fun claimGroup(limit: Int): List<Envelope> {
        require(limit in 1..32)
        val count = checkNotNull(redis.evalToLong(
            CLAIM_GROUP, listOf(RETRY, WORK, processingKey), listOf(limit.toString()),
        )).toInt()
        check(count in 0..limit) { "Pulse slot has outstanding receipts" }
        if (count == 0) return emptyList()
        val receipts = redis.lrange(processingKey, 0, count - 1)
        check(receipts.size == count) { "Incomplete Pulse claim" }
        return receipts.map { checkNotNull(decode(it)) }
    }

    internal suspend fun confirmGroup(group: List<Envelope>) {
        require(group.size in 1..32)
        val result = redis.evalToLong(ACK_GROUP, listOf(processingKey, COUNTER_CONSUMED), group.map { it.receipt })
        check(result == group.size.toLong()) { "Unconfirmed Pulse group" }
    }

    /** Counted per batch; per-event totals are a database question, not a queue one. */
    suspend fun onPersisted(envelope: Envelope) {
        val result = redis.evalToLong(ACK, listOf(processingKey, COUNTER_CONSUMED), listOf(envelope.receipt))
        check(result == 1L) { "Missing or unconfirmed Pulse processing receipt" }
    }

    /**
     * Record a failed attempt. Below [maxAttempts] the batch goes back on the retry list; at the
     * limit it is dead-lettered instead of being retried forever, because a batch that has failed
     * this many times is failing for a reason a retry will not fix, and spinning on it would block
     * everything behind it.
     */
    suspend fun onFailed(envelope: Envelope, error: String, maxAttempts: Int) {
        val next = envelope.copy(attempts = envelope.attempts + 1, lastError = error.take(500))
        if (next.attempts >= maxAttempts) {
            redis.rpush(DEAD, json.encodeToString(Envelope.serializer(), next))
            redis.incr(COUNTER_DEAD)
        } else {
            redis.rpush(RETRY, json.encodeToString(Envelope.serializer(), next))
            redis.incr(COUNTER_FAILED)
        }
        // Push first, then remove the claim. A crash between these operations can duplicate work,
        // which event-id idempotency absorbs; reversing them could permanently lose it.
        redis.lrem(processingKey, 1, envelope.receipt)
    }

    /**
     * Keep a permanently rejected submission as evidence without retrying it. Package-policy
     * failures cannot heal through retries; an operator can change the App policy and replay it.
     */
    suspend fun reject(payload: String, error: String, nowMs: Long) {
        val envelope = Envelope(payload, attempts = 1, firstSeenMs = nowMs, lastError = error.take(500))
        redis.rpush(DEAD, json.encodeToString(Envelope.serializer(), envelope))
        redis.incr(COUNTER_REJECTED)
        redis.incr(COUNTER_DEAD)
    }

    /** Move every dead-lettered batch back to the retry list. Returns how many were moved. */
    suspend fun replayDeadLetters(limit: Int = 1000): Int {
        var moved = 0
        while (moved < limit) {
            val raw = redis.lrange(DEAD, 0, 0).firstOrNull() ?: break
            val envelope = checkNotNull(decode(raw)).copy(attempts = 0, lastError = null)
            val replacement = json.encodeToString(Envelope.serializer(), envelope)
            // A concurrent replay or purge may have moved the head. Stop on
            // contention rather than popping a different operator's batch.
            val result = redis.evalToLong(REPLAY_HEAD, listOf(DEAD, RETRY), listOf(raw, replacement))
            if (result == 0L) break
            check(result == 1L) { "Unconfirmed Pulse dead-letter replay" }
            moved++
        }
        return moved
    }

    suspend fun purgeDeadLetters(): Int {
        var removed = 0
        while (redis.lpop(DEAD) != null) removed++
        return removed
    }

    /** Return claims left by the previous process to the retry queue, preserving FIFO order. */
    suspend fun recoverProcessing(): Int {
        var recovered = 0
        while (redis.lmove(processingKey, RETRY) != null) recovered++
        return recovered
    }

    /** Newest-first is wrong here: the oldest dead letters are the ones an operator needs to see. */
    suspend fun peekDeadLetters(limit: Int = 50): List<Envelope> =
        redis.lrange(DEAD, 0, limit - 1).mapNotNull { decode(it) }

    suspend fun depth(): QueueDepth = QueueDepth(
        // No LLEN in the client contract, so depth comes from LRANGE. Bounded on purpose: an exact
        // count of a runaway queue is not worth the memory to materialise it.
        work = redis.lrange(WORK, 0, DEPTH_PROBE - 1).size,
        retry = redis.lrange(RETRY, 0, DEPTH_PROBE - 1).size,
        processing = redis.lrange(processingKey, 0, DEPTH_PROBE - 1).size,
        dead = redis.lrange(DEAD, 0, DEPTH_PROBE - 1).size,
        truncatedAt = DEPTH_PROBE,
    )

    suspend fun counters(): QueueCounters = QueueCounters(
        enqueued = counter(COUNTER_ENQUEUED),
        consumed = counter(COUNTER_CONSUMED),
        failed = counter(COUNTER_FAILED),
        dead = counter(COUNTER_DEAD),
        rejected = counter(COUNTER_REJECTED),
    )

    private suspend fun counter(key: String): Long = redis.getValue(key)?.toLongOrNull() ?: 0L

    private fun decode(raw: String): Envelope? = try {
        json.decodeFromString(Envelope.serializer(), raw)
    } catch (_: Throwable) {
        // A payload written before the envelope existed, or by something else entirely. Treat the
        // whole string as the payload rather than discarding data we cannot parse.
        Envelope(payload = raw)
    }.copy(receipt = raw)

    @Serializable
    data class QueueDepth(
        val work: Int,
        val retry: Int,
        val processing: Int = 0,
        val dead: Int,
        val truncatedAt: Int,
    )

    @Serializable
    data class QueueCounters(
        val enqueued: Long,
        val consumed: Long,
        val failed: Long,
        val dead: Long,
        val rejected: Long = 0,
    )

    companion object {
        // A node restart between the list mutation and INCR used to skew the
        // counters. Never retry an ambiguous reply with separate commands.
        // Bound response memory even if many large uploads arrive together.
        // Always admit one item to avoid starving a large head of queue.
        private const val CLAIM_GROUP = """
            if redis.call('LLEN', KEYS[3]) ~= 0 then return -1 end
            local count, bytes = 0, 0
            for i=1,2 do
                while count < tonumber(ARGV[1]) do
                    local item = redis.call('LINDEX', KEYS[i], 0)
                    if not item then break end
                    if count > 0 and bytes + #item > 524288 then return count end
                    redis.call('LMOVE', KEYS[i], KEYS[3], 'LEFT', 'RIGHT')
                    bytes = bytes + #item
                    count = count + 1
                end
            end
            return count
        """
        private const val ACK_GROUP = """
            if redis.call('LLEN', KEYS[1]) ~= #ARGV then return 0 end
            for i=1,#ARGV do
                if redis.call('LINDEX', KEYS[1], i-1) ~= ARGV[i] then return 0 end
            end
            for i=1,#ARGV do redis.call('LREM', KEYS[1], 1, ARGV[i]) end
            redis.call('INCRBY', KEYS[2], #ARGV)
            return #ARGV
        """

        private const val ENQUEUE = """
            redis.call('RPUSH', KEYS[1], ARGV[1])
            redis.call('INCR', KEYS[2])
            return 1
        """
        private const val ACK = """
            if redis.call('LREM', KEYS[1], 1, ARGV[1]) ~= 1 then return 0 end
            redis.call('INCR', KEYS[2])
            return 1
        """

        // Redis scripts do not roll back prior commands on error. Append first
        // so a failed write cannot erase the only durable copy.
        private const val REPLAY_HEAD = """
            if redis.call('LINDEX', KEYS[1], 0) ~= ARGV[1] then return 0 end
            redis.call('RPUSH', KEYS[2], ARGV[2])
            redis.call('LPOP', KEYS[1])
            return 1
        """

        /** Batches waiting for a first attempt. */
        const val WORK = "pulse:ingest:q"
        /** Batches whose write failed and that are due another attempt. */
        const val RETRY = "pulse:ingest:retry"
        /** Batches that exhausted their attempts; kept for inspection and manual replay. */
        const val DEAD = "pulse:ingest:dead"
        /** Claimed but not yet committed to PostgreSQL. */
        const val PROCESSING = "pulse:ingest:processing"

        private const val COUNTER_ENQUEUED = "pulse:ingest:stat:enqueued"
        private const val COUNTER_CONSUMED = "pulse:ingest:stat:consumed"
        private const val COUNTER_FAILED = "pulse:ingest:stat:failed"
        private const val COUNTER_DEAD = "pulse:ingest:stat:dead"
        private const val COUNTER_REJECTED = "pulse:ingest:stat:rejected"

        private const val DEPTH_PROBE = 5_000

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
