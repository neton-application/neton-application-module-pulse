package init

import neton.core.annotations.Module

/**
 * Pulse ingest module: receives PulseKit client event batches over a msgtrans long connection,
 * queues them into Redis, and a consumer persists them into the analytics/apm store. This is the
 * server half of the PulseKit SDK (analytics + APM, 友盟/U-APM class). No IM/PrivChat logic.
 *
 * Neton supervises the ingest service. [PulseRuntimeBootstrap] registers the Redis consumer.
 */
@Module(dependsOn = ["system"], migrations = true)
object PulseModule {
    const val MODULE_ID = "pulse"
}
