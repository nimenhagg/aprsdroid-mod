package org.aprsdroid.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.aprsdroid.app.data.repository.LatestQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceStartupTest {
    @Test fun noRadioBeforeMigrationOrAfterFailureOrStop() = runBlocking {
        for (mode in listOf("success", "failure", "stop")) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val open = CompletableDeferred<Result<Unit>>()
            var transmissions = 0
            var failures = 0
            var opens = 0
            val gate = ServiceStartup(scope, { opens++; open.await() }, { failures++ })
            repeat(2) { gate.start { assertTrue(gate.ready); transmissions++ } }
            yield()
            assertEquals(1, opens)
            assertEquals(0, transmissions)
            if (mode == "stop") gate.stop()
            open.complete(if (mode == "failure") Result.failure(Exception()) else Result.success(Unit))
            yield()
            gate.stop()
            gate.start { transmissions++ }
            assertEquals(if (mode == "success") 1 else 0, transmissions)
            assertEquals(if (mode == "failure") 1 else 0, failures)
        }
    }

    @Test fun drainWritesInOrderButCancelRadioQueue() = runBlocking {
        val writes = mutableListOf<Int>()
        val errors = mutableListOf<Exception>()
        val worker = OrderedWorker<Int>(64, { batch -> yield(); writes.addAll(batch) }) { errors.add(it) }
        repeat(100) { n -> worker.submit(n) }
        worker.submit(100)
        worker.close()
        withTimeout(5000) { worker.join() }
        assertEquals((0..100).toList(), writes)
        assertEquals(0, errors.size)

        val radio = radioWorker { errors.add(it) }
        val entered = CompletableDeferred<Unit>()
        radio.submit { entered.complete(Unit); awaitCancellation() }
        radio.submit { writes.add(-1) }
        withTimeout(5000) { entered.await() }
        radio.cancel()
        withTimeout(5000) { radio.join() }
        assertEquals(100, writes.last())
        assertEquals(0, errors.size)
    }

    @Test fun retainedQueryCanRefreshAfterOpenIsRetried() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val loaded = CompletableDeferred<Int>()
        val queue = LatestQuery(scope, 0, query = {
            if (it == 0) throw kotlinx.coroutines.CancellationException("unavailable")
            it
        }, onResult = { value, _ -> loaded.complete(value) }, onFailure = { throw it }, intervalMs = 0)
        queue.refresh(0)
        yield()
        queue.refresh(1)
        assertEquals(1, withTimeout(5000) { loaded.await() })
        scope.cancel()
    }
}
