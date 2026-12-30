package ingest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DisconnectTest {
    @Test
    fun burstSurvivesSaturatedQueueAndEarlyClose() = runTest {
        val queue = Channel<String>(1024)
        val closed = List(1280) { CompletableDeferred<Unit>() }
        closed.first().complete(Unit) // socket closed before database registration
        val jobs = closed.mapIndexed { i, signal -> trackDisconnect(signal, "id-$i", queue) }
        closed.forEach { it.complete(Unit) }
        yield()
        assertTrue(jobs.any { !it.isCompleted })
        val received = mutableSetOf<String>()
        val consumer = launch { for (id in queue) assertTrue(received.add(id)) }
        jobs.forEach { it.join() }
        queue.close()
        consumer.join()
        assertEquals(closed.indices.map { "id-$it" }.toSet(), received)
    }

    @Test
    fun cleanupBacksOffAndDoesNotSwallowShutdown() = runTest {
        var failures = 0
        retryCleanup({ failures++ }) { if (failures < 3) error("temporary") }
        assertEquals(3, failures)
        assertFailsWith<CancellationException> {
            retryCleanup({ error("must not retry cancellation") }) { throw CancellationException() }
        }
    }
}
