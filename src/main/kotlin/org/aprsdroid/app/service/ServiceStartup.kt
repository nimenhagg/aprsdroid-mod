package org.aprsdroid.app.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Main-thread lifecycle. The radio worker also checks the gate before submitting a packet. */
internal class ServiceStartup(
    private val scope: CoroutineScope,
    private val open: suspend () -> Result<*>,
    private val failed: (Throwable) -> Unit,
) {
    @Volatile var ready = false
        private set
    @Volatile var stopped = false
        private set
    private var opening = false

    fun start(onReady: () -> Unit) {
        if (stopped || opening) return
        if (ready) return onReady()
        opening = true
        scope.launch {
            val result = open()
            opening = false
            if (stopped) return@launch
            val error = result.exceptionOrNull()
            if (error != null) {
                stop()
                failed(error)
            } else {
                ready = true
                onReady()
            }
        }
    }

    fun stop() {
        stopped = true
        ready = false
        scope.cancel()
    }
}
