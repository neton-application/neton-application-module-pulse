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
 * The current PROCESSING recovery contract assumes one active consumer instance. Before running
 * multiple server nodes, replace startup-wide recovery with per-consumer leases (or Redis Streams)
 * so one live node cannot reclaim another live node's in-flight batch.
 */
class PulseConsumer(
    private val queue: PulseQueue,
    private val ingest: PulseIngestLogic,
    private val audit: PulseAuditLogic,
    private val crashes: PulseCrashLogic,
    private val log: Logger,
    private val idleDelayMs: Long = 200,
    private val burst: Int = 64,
    private val maxAttempts: Int = 5,
) : NetonLifecycle {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override suspend fun start() {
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
                        val envelope = queue.dequeue() ?: break
                        consume(envelope)
                        handled++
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

    private suspend fun consume(envelope: PulseQueue.Envelope) {
        val rows = try {
            IngestCodec.toRows(IngestCodec.decodeBatch(envelope.payload.encodeToByteArray()))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            queue.onFailed(envelope, failure.message ?: failure.toString(), maxAttempts)
            return
        }
        try {
            ingest.persist(rows)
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
        val now = nowMs()
        try {
            audit.evaluate(rows, now)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            log.warn("pulse audit evaluation failed: ${failure.message}")
        }
        try {
            crashes.aggregate(rows, now)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            log.warn("pulse crash aggregation failed: ${failure.message}")
        }
    }

    private fun nowMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    override suspend fun stop() {
        scope.cancel()
        log.info("pulse consumer stopped")
    }
}
