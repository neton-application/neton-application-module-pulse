package consume

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ingest.IngestCodec
import logic.PulseAuditLogic
import logic.PulseCrashLogic
import logic.PulseIngestLogic
import neton.core.component.NetonLifecycle
import neton.logging.Logger
import queue.PulseQueue
import kotlin.time.TimeSource
import neton.database.api.DbContext
import table.PulseEventTable

/**
 * Drains the ingest queue into the database.
 *
 * neton-redis exposes non-blocking LMOVE — no blocking stream consumer — so this is a poll loop:
 * atomically claim into PROCESSING, drain up to a burst per tick, and back off when idle.
 *
 * What it does *not* do any more is drop a batch it failed to write. The previous version logged a
 * warning and moved on, which turned every transient database hiccup into permanent data loss for
 * events the client had already been told were delivered. A failed batch now goes back for another
 * attempt, and after [maxAttempts] lands in the dead letter list where an operator can see it and
 * replay it. Retries are safe because the insert is idempotent on event_id.
 *
 * Each concurrent consumer needs a distinct stable PULSE_CONSUMER_ID. Restart
 * with the same ID only after the previous owner has stopped. A replacement
 * then reclaims its own list without disturbing other active replicas.
 */
class PulseConsumer(
    private val db: DbContext,
    private val queue: PulseQueue,
    private val ingest: PulseIngestLogic,
    private val audit: PulseAuditLogic,
    private val crashes: PulseCrashLogic,
    private val log: Logger,
    private val idleDelayMs: Long = 200,
    private val burst: Int = 64,
    private val maxAttempts: Int = 5,
    private val groupSize: Int = 32,
    private val trace: Boolean = false,
) : NetonLifecycle {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override suspend fun start() {
        // Independent of Redis recovery and consumer slot ownership.
        scope.launch {
            while (isActive) {
                try {
                    if (!projectNext()) delay(idleDelayMs)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    log.warn("pulse projection retry: ${failure::class.simpleName}")
                    delay(1_000)
                }
            }
        }
        scope.launch {
            // A Redis failure may occur after LMOVE but before reading its reply,
            // or after the DB commit and before LREM. Reclaim before resuming.
            var recover = true
            var backoff = idleDelayMs
            while (isActive) {
                try {
                    if (recover) {
                        val recovered = queue.recoverProcessing()
                        if (recovered > 0) log.warn("pulse recovered $recovered unacknowledged batches")
                        recover = false
                    }
                    var handled = 0
                    while (handled < burst && isActive) {
                        val start = TimeSource.Monotonic.markNow()
                        val group = if (groupSize == 1) listOfNotNull(queue.dequeue())
                            else queue.claimGroup(minOf(groupSize, burst - handled))
                        if (group.isEmpty()) break
                        val claimUs = start.elapsedNow().inWholeMicroseconds
                        if (groupSize == 1 || !consumeGroup(group, claimUs)) {
                            // Isolate malformed or failed batches. Preserve each retry budget.
                            for (envelope in group) consume(envelope)
                        }
                        handled += group.size
                    }
                    backoff = idleDelayMs
                    if (handled == 0) delay(idleDelayMs)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    recover = true
                    log.warn("pulse queue unavailable; retry in ${backoff}ms: ${failure.message}")
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(5_000)
                }
            }
        }
    }

    private suspend fun consumeGroup(group: List<PulseQueue.Envelope>, claimUs: Long): Boolean {
        val batches = try {
            group.map { IngestCodec.toRows(IngestCodec.decodeBatch(it.payload.encodeToByteArray())) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return false
        }
        // Bound SQL parameters and preserve per-batch side effects for non-events.
        if (batches.sumOf { it.size } > 512) return false
        val rows = batches.filterIndexed { i, _ -> !group[i].eventsCommitted }.flatten()
        val start = TimeSource.Monotonic.markNow()
        try {
            ingest.persist(rows)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return false
        }
        val persisted = start.elapsedNow().inWholeMicroseconds
        queue.confirmGroup(group)
        if (trace) {
            val ack = start.elapsedNow().inWholeMicroseconds - persisted
            println("pulse-drain batches=${group.size} rows=${rows.size} claimUs=$claimUs persistUs=$persisted ackUs=$ack")
        }
        return true
    }

    private suspend fun consume(envelope: PulseQueue.Envelope) {
        val rows = try {
            IngestCodec.toRows(IngestCodec.decodeBatch(envelope.payload.encodeToByteArray()))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            queue.onFailed(envelope, failure.message ?: failure.toString(), maxAttempts)
            return
        }
        try {
            if (!envelope.eventsCommitted) ingest.persist(rows)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // Keep the claim durable during a transient database interruption.
            // Bounded retries also prevent a bad row blocking the entire queue.
            val delayMs = 500L shl envelope.attempts.coerceIn(0, 4)
            log.warn("pulse persistence failed (attempt ${envelope.attempts + 1}/$maxAttempts): ${failure.message}")
            delay(delayMs)
            queue.onFailed(envelope, failure.message ?: failure.toString(), maxAttempts)
            return
        }
        // Redis acknowledgement errors are not database failures and must not
        // exhaust a valid batch's retry budget.
        queue.onPersisted(envelope)
    }

    // Both projections update shared counters using read/modify/write. Serialize
    // them across replicas until those updates can run independently per key.
    private suspend fun projectNext(): Boolean {
        var selected: Long? = null
        var attempt = 0
        return try {
            db.transaction {
                val task = fetchAll(
                    """SELECT event_row_id, attempts FROM pulse_event_work
                       WHERE due_ms <= :now ORDER BY due_ms, event_row_id LIMIT 1 FOR UPDATE SKIP LOCKED""",
                    mapOf("now" to nowMs()),
                ).singleOrNull() ?: return@transaction false
                if (fetchAll(
                        "SELECT 1 AS locked WHERE pg_try_advisory_xact_lock(1823457, 73901)",
                        emptyMap(),
                    ).isEmpty()
                ) return@transaction false
                val id = task.long("event_row_id")
                selected = id
                attempt = task.long("attempts").toInt()
                val event = checkNotNull(PulseEventTable.get(id))
                val time = event.createdAt ?: nowMs()
                if (event.kind == "Runtime") audit.evaluate(listOf(event), time)
                else crashes.aggregate(listOf(event), time)
                check(execute("DELETE FROM pulse_event_work WHERE event_row_id=:id", mapOf("id" to id)) == 1L)
                true
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            val id = selected ?: throw failure
            // The transaction rolled back. A peer may already have retried this row.
            val backoff = (1_000L shl attempt.coerceIn(0, 9)).coerceAtMost(300_000L)
            db.execute(
                """UPDATE pulse_event_work SET attempts=attempts+1, due_ms=:due
                   WHERE event_row_id=:id AND attempts=:attempt""",
                mapOf("due" to nowMs() + backoff, "id" to id, "attempt" to attempt),
            )
            log.warn("pulse projection deferred row=$id attempt=$attempt cause=${failure::class.simpleName}")
            true
        }
    }

    private fun nowMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    override suspend fun stop() {
        scope.cancel()
        log.info("pulse consumer stopped")
    }
}
