package ingest

import kotlinx.coroutines.*
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.fail

class PulseListenerTest {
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
