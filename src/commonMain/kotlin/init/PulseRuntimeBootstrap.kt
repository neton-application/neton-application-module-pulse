package init

import consume.PulseConsumer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import logic.PulseAuditLogic
import logic.PulseAlertLogic
import logic.PulseCrashLogic
import logic.PulseIngestLogic
import neton.core.component.NetonContext
import neton.logging.LoggerFactory
import neton.redis.RedisClient
import queue.PulseQueue

/** Bind the shared queue before Neton constructs the ingest service. */
object PulseRuntimeBootstrap {
    @OptIn(ExperimentalForeignApi::class)
    fun initialize(ctx: NetonContext) {
        val loggerFactory = ctx.get(LoggerFactory::class)
        val redis = ctx.get(RedisClient::class)
        val ingestLogic = ctx.get(PulseIngestLogic::class)
        val auditLogic = ctx.get(PulseAuditLogic::class)
        val crashLogic = ctx.get(PulseCrashLogic::class)

        // The outbound client is owned by the application; this module only borrows it and must
        // never close it. Absent, alerts are still evaluated and recorded — they just have
        // nowhere to be delivered, which the record says explicitly.
        ctx.get(PulseAlertLogic::class).httpClient = ctx.getOrNull(neton.http.client.HttpClient::class)

        // One queue instance shared by both ends, and bound into the context so the admin
        // controller can report on and operate the very same lists the pipeline uses.
        val queue = PulseQueue(redis, getenv("PULSE_CONSUMER_ID")?.toKString()) { ingestLogic.persist(it) }
        ctx.bind(PulseQueue::class, queue)

        val consumer = PulseConsumer(
            ctx.get(neton.database.api.DbContext::class), queue, ingestLogic, auditLogic, crashLogic, loggerFactory.get("pulse.consumer"),
            groupSize = getenv("PULSE_CONSUMER_GROUP_SIZE")?.toKString()?.toInt()?.also { require(it in 1..32) } ?: 32,
            trace = getenv("PULSE_DRAIN_TRACE")?.toKString() == "1",
        )

        ctx.lifecycle.register("pulse-consumer", consumer)
    }
}
