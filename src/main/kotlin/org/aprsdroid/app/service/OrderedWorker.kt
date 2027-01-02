package org.aprsdroid.app.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A single consumer keeps FIFO ordering across suspension points, including Room transactions. */
internal class OrderedWorker<T : Any>(
    private val maxBatch: Int,
    private val consume: suspend (List<T>) -> Unit,
    private val report: (Exception) -> Unit,
) {
    private val tasks = Channel<T>(Channel.UNLIMITED)
    private val worker = CoroutineScope(Dispatchers.IO).launch {
        for (task in tasks) {
            if (!isActive) break
            try {
                val batch = ArrayList<T>(maxBatch)
                batch.add(task)
                while (batch.size < maxBatch) batch.add(tasks.tryReceive().getOrNull() ?: break)
                consume(batch)
            } catch (error: Exception) {
                if (isActive) report(error)
            }
        }
    }

    fun submit(task: T) {
        tasks.trySend(task)
    }

    /** Drain accepted writes. Radio work must instead be cancelled when the service stops. */
    fun close() { tasks.close() }

    suspend fun join() = worker.join()

    fun cancel() {
        tasks.cancel()
        worker.cancel()
    }
}

internal fun radioWorker(report: (Exception) -> Unit) =
    OrderedWorker<suspend () -> Unit>(1, { it.single().invoke() }, report)
