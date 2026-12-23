package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopConnectionRuntimeMatrixTest {
    @Test
    fun `disconnect cancels startup and waits for it to settle before returning`() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val next = FakeSession()
        val starts = AtomicInteger()
        val connection = connection {
            if (starts.incrementAndGet() == 1) {
                entered.countDown()
                try {
                    release.await()
                    error("Startup released without cancellation")
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    awaitIgnoringInterrupt(release)
                    throw IllegalStateException("Startup cancelled")
                }
            }
            next
        }
        val attempt = CompletableFuture.supplyAsync { connection.connect(true) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stopping = CompletableFuture.runAsync { connection.disconnect() }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            assertFalse(stopping.isDone)
            release.countDown()
            stopping.get(5, TimeUnit.SECONDS)
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
        } finally {
            release.countDown()
            attempt.get(5, TimeUnit.SECONDS)
            connection.stopAndClose()
        }
        assertEquals(1, next.closeCalls.get())
    }

    @Test
    fun `reentrant disconnect requests cancellation without interrupting the startup thread`() {
        val session = FakeSession()
        lateinit var connection: UrnetworkDesktopConnection
        connection = this.connection {
            connection.disconnect()
            assertFalse(Thread.currentThread().isInterrupted)
            session
        }
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, connection.connect(true))
        assertEquals(1, session.closeCalls.get())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
    }

    @Test
    fun `disconnect retries a failed cancellation cleanup before returning`() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = FakeSession(closeFailureOnFirstAttempt = IllegalStateException("close failed"))
        val connection = connection {
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                interrupted.countDown()
                awaitIgnoringInterrupt(release)
            }
            session
        }
        val attempt = CompletableFuture.supplyAsync { runCatching { connection.connect(true) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stopping = CompletableFuture.runAsync { connection.disconnect() }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            assertFalse(stopping.isDone)
            release.countDown()
            stopping.get(5, TimeUnit.SECONDS)
            assertTrue(attempt.get(5, TimeUnit.SECONDS).isFailure)
            assertEquals(2, session.closeCalls.get())
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().cleanupPending)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `connect and cancel result matrix rejects transitions outside startup`() {
        val session = FakeSession()
        var starts = 0
        val connection = connection {
            starts++
            session
        }

        assertFalse(connection.cancelConnect())
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
        assertEquals(1, starts)
        assertFalse(connection.cancelConnect())
        assertThrows(IllegalStateException::class.java) { connection.connect(true) }
        assertEquals(1, starts)
        assertTrue(connection.stopAndClose())
        assertFalse(connection.cancelConnect())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
    }

    @Test
    fun `cancel after startup returns closes late session and allows a fresh connection`() {
        val enteredStart = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val firstSession = FakeSession()
        val nextSession = FakeSession()
        val starts = AtomicInteger()
        val connection = connection {
            if (starts.incrementAndGet() == 1) {
                enteredStart.countDown()
                awaitIgnoringInterrupt(releaseStart)
                firstSession
            } else {
                nextSession
            }
        }
        val attempt = CompletableFuture.supplyAsync { connection.connect(termsAccepted = true) }

        assertTrue(enteredStart.await(5, TimeUnit.SECONDS))
        assertTrue(connection.cancelConnect())
        releaseStart.countDown()

        assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
        assertEquals(1, firstSession.closeCalls.get())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().cleanupPending)
        assertNull(connection.exitSignal())
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
        assertEquals(2, starts.get())
        connection.disconnect()
        assertEquals(1, nextSession.closeCalls.get())
    }

    @Test
    fun `late session close failure is retained and disconnect retries its ownership cleanup`() {
        val enteredStart = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val closeFailure = IllegalStateException("cancel cleanup failed")
        val session = FakeSession(closeFailureOnFirstAttempt = closeFailure)
        val connection = connection {
            enteredStart.countDown()
            awaitIgnoringInterrupt(releaseStart)
            session
        }
        val attempt = CompletableFuture.supplyAsync {
            runCatching { connection.connect(termsAccepted = true) }.exceptionOrNull()
        }

        assertTrue(enteredStart.await(5, TimeUnit.SECONDS))
        assertTrue(connection.cancelConnect())
        releaseStart.countDown()

        assertSame(closeFailure, attempt.get(5, TimeUnit.SECONDS))
        val failed = connection.snapshot()
        assertEquals(UrnetworkDesktopConnection.State.FAILED, failed.state)
        assertEquals(closeFailure.message, failed.failure)
        assertSame(closeFailure, failed.diagnosticFailure)
        assertTrue(failed.cleanupPending)
        assertSame(session.exit, connection.exitSignal())

        connection.disconnect()

        assertEquals(2, session.closeCalls.get())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().cleanupPending)
    }

    @Test
    fun `stop helper restores interruption and reports cleanup failures without losing ownership`() {
        val session = FakeSession(closeFailureOnFirstAttempt = InterruptedException("interrupted close"))
        val connection = connection { session }
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))

        assertFalse(connection.stopAndClose())
        assertTrue(Thread.currentThread().isInterrupted)
        assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
        assertTrue(connection.snapshot().cleanupPending)
        assertEquals(1, session.closeCalls.get())

        Thread.interrupted()
        assertTrue(connection.stopAndClose())
        assertEquals(2, session.closeCalls.get())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
    }

    @Test
    fun `repeated disconnect is idempotent and resets stale verification`() {
        val session = FakeSession()
        val connection = connection { session }

        connection.disconnect()
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
        assertTrue(connection.markVerified())
        connection.disconnect()
        connection.disconnect()

        assertEquals(1, session.closeCalls.get())
        assertFalse(connection.markVerified())
        assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().cleanupPending)
    }

    private fun connection(start: (Boolean) -> UrnetworkDesktopRuntimeSession) =
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(Path.of("."), "test"), startSession = start)

    private fun awaitIgnoringInterrupt(latch: CountDownLatch) {
        while (true) {
            try {
                latch.await()
                break
            } catch (_: InterruptedException) {
            }
        }
    }

    private class FakeSession(
        private val closeFailureOnFirstAttempt: Throwable? = null,
    ) : UrnetworkDesktopRuntimeSession {
        val exit = CompletableFuture<Throwable>()
        val closeCalls = AtomicInteger()
        private val alive = AtomicBoolean(true)

        override fun isReady(): Boolean = alive.get()

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            val attempt = closeCalls.incrementAndGet()
            if (attempt == 1) closeFailureOnFirstAttempt?.let { throw it }
            alive.set(false)
        }
    }
}
