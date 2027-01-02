package org.aprsdroid.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Serial, conflated queries. Request/result callbacks share the caller's scope dispatcher. */
internal class LatestQuery<Request, Result>(
    scope: CoroutineScope,
    initialRequest: Request,
    private val query: suspend (Request) -> Result,
    private val onResult: (Result, Request) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val intervalMs: Long = 250L,
    private val immediateOnChange: Boolean = false,
) {
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private var latest = initialRequest

    init {
        scope.launch {
            var lastStarted = initialRequest
            for (request in requests) {
                // Fixed batching window: continuous RX must not starve the visible page.
                if (!immediateOnChange) {
                    delay(intervalMs)
                } else if (latest == lastStarted) {
                    // Let a new selection interrupt a pending batch for the old station.
                    withTimeoutOrNull(intervalMs) {
                        while (latest == lastStarted) requests.receive()
                    }
                }
                while (requests.tryReceive().isSuccess) { /* fold the current burst */ }
                val current = latest
                lastStarted = current
                try {
                    val result = query(current)
                    // A filter toggle during IO must not publish the previous filter's rows.
                    if (current == latest) onResult(result, current)
                } catch (cancelled: CancellationException) {
                    // A failed open cancels the request. A retained ViewModel must accept refreshes
                    // after the user retries. Only cancellation of the owner ends the consumer.
                    currentCoroutineContext().ensureActive()
                } catch (error: Exception) {
                    onFailure(error)
                }
            }
        }
    }

    fun refresh(request: Request) {
        latest = request
        requests.trySend(Unit)
    }
}
