package ingest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Never suspend the msgtrans reactor. The service owns one waiter per accepted
// connection. Backpressure is applied here, not by dropping the 1025th close.
internal fun CoroutineScope.trackDisconnect(
    closed: Deferred<Unit>,
    id: String,
    queue: SendChannel<String>,
) = launch {
    closed.await()
    queue.send(id)
}

internal suspend fun retryCleanup(
    onFailure: (Exception) -> Unit,
    action: suspend () -> Unit,
) {
    var waitMs = 100L
    while (true) {
        try {
            action()
            return
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            onFailure(failure)
            delay(waitMs)
            waitMs = (waitMs * 2).coerceAtMost(5_000)
        }
    }
}
