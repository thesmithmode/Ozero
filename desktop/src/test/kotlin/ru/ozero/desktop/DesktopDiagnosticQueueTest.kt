package ru.ozero.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopDiagnosticQueueTest {
    @Test
    fun `flush drains accepted final engine events in order and closes admission`() {
        val queue = DesktopDiagnosticQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val events = CopyOnWriteArrayList<String>()
        try {
            listOf("Opera stopped", "URnetwork stopped", "timeout").forEach { event ->
                queue.submit(scope) { events += event }
            }
            assertTrue(queue.closeAndFlush())
            queue.submit(scope) { events += "late" }
            assertEquals(listOf("Opera stopped", "URnetwork stopped", "timeout"), events)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `blocked writer times out without allowing later operations`() {
        val queue = DesktopDiagnosticQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1)
        val released = CompletableDeferred<Unit>()
        val finished = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        try {
            queue.submit(scope) {
                entered.countDown()
                released.await()
                events += "finished"
                finished.countDown()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(queue.closeAndFlush(timeoutMillis = 20))
            queue.submit(scope) { events += "late" }
            released.complete(Unit)
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("finished"), events)
        } finally {
            released.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `cancelled queued operation never reports a successful flush`() {
        val queue = DesktopDiagnosticQueue()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1)
        queue.submit(scope) {
            entered.countDown()
            CompletableDeferred<Unit>().await()
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        scope.cancel()
        assertFalse(queue.closeAndFlush())
    }
}
