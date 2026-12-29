package ingest

import kotlinx.coroutines.*
import msgtrans.transport.Transport
import neton.io.net.runReactor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.test.fail

class PulseListenerTest {
    @Test
    fun drainClosesConnectedSessionsBeforeRebinding() = runReactor {
        withTimeout(15_000) {
            val port = Random.nextInt(20000, 29000)
            repeat(3) {
                val ready = CompletableDeferred<Unit>()
                val closed = CompletableDeferred<Unit>()
                val listener = PulseListener("127.0.0.1", port, { ready.complete(Unit) }) { connection ->
                    connection.onClose { closed.complete(Unit) }
                    connection.onRequest { payload, _ -> payload }
                }
                val job = launch { listener.run() }
                try {
                    ready.await()
                    val client = Transport.connect(this, "127.0.0.1", port)
                    try {
                        val response = client.request("connect".encodeToByteArray(), bizType = PulseBizType.CLIENT_CONNECT)
                        assertEquals("connect", response.decodeToString())
                        listener.drain()
                        job.join()
                        assertTrue(closed.isCompleted, "Listener returned before dispatching the connection close")
                    } finally {
                        client.close()
                    }
                } finally {
                    listener.drain()
                    job.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun drainAndCancellationReleaseThePort() = runBlocking {
        withTimeout(10_000) {
            val port = Random.nextInt(30000, 49000)
            repeat(3) { generation ->
                val ready = CompletableDeferred<Unit>()
                val listener = PulseListener("127.0.0.1", port, { ready.complete(Unit) }) {}
                val job = launch { listener.run() }
                ready.await()
                if (generation == 1) job.cancel() else listener.drain()
                job.join()
            }
        }
    }

    @Test
    fun invalidPortNeverReportsReady() = runBlocking {
        assertFailsWith<IllegalArgumentException> {
            PulseListener("127.0.0.1", -1, { fail("unexpected readiness") }) {}.run()
        }
        Unit
    }
}
