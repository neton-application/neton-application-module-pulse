package ingest

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import msgtrans.transport.Connection
import msgtrans.transport.ConnectionConfig
import msgtrans.transport.Transport

internal class PulseListener(
    private val host: String,
    private val port: Int,
    private val onReady: () -> Unit,
    private val onConnection: (Connection) -> Unit,
) {
    private val stopping = CompletableDeferred<Unit>()

    fun drain() {
        stopping.complete(Unit)
    }

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    suspend fun run() = coroutineScope {
        require(port in 1..65535) { "Invalid Pulse ingest port" }
        newSingleThreadContext("pulse-msgtrans").use { thread ->
            coroutineScope {
                val listener = async(thread) { listen() }
                try {
                    listener.await()
                } finally {
                    // runReactor has its own event loop. Wake it even on startup cancellation.
                    stopping.complete(Unit)
                }
            }
        }
    }

    private fun listen() = neton.io.net.runReactor {
        val sessions = SupervisorJob(currentCoroutineContext().job)
        try {
            val server = Transport.bind(
                CoroutineScope(currentCoroutineContext() + sessions),
                host,
                port,
                ConnectionConfig(requiredFirstRequestBizType = PulseBizType.CLIENT_CONNECT),
                onConnection = onConnection,
            )
            val accepting = async { server.acceptLoop() }
            try {
                onReady()
                select<Unit> {
                    stopping.onAwait { }
                    accepting.onAwait { error("Pulse listener exited unexpectedly") }
                }
            } finally {
                withContext(NonCancellable) {
                    // Closing a live accept raises ClosedException on the reactor.
                    accepting.cancelAndJoin()
                    server.close()
                    sessions.cancelAndJoin()
                    server.awaitReactors()
                }
            }
        } finally {
            sessions.cancel()
        }
    }
}
