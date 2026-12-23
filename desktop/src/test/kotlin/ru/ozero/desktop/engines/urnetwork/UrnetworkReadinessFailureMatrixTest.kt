package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkReadinessFailureMatrixTest {
    @Test
    fun `unready or failing sessions are closed before a new start is admitted`() {
        for (readinessFailure in listOf(null, IllegalStateException("readiness failed"))) {
            val session = Session().apply { failure = readinessFailure }
            val connection = connection { session }
            val failure = assertThrows(IllegalStateException::class.java) { connection.connect(true) }

            if (readinessFailure == null) {
                assertEquals("URnetwork packet bridge is not ready", failure.message)
            } else {
                assertSame(readinessFailure, failure)
            }
            assertEquals(1, session.closes)
            assertFalse(connection.snapshot().cleanupPending)
            assertSame(failure, connection.snapshot().diagnosticFailure)
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed readiness and failed cleanup retain the session until retry`() {
        val readiness = IllegalStateException("readiness failed")
        val cleanup = IllegalStateException("cleanup failed")
        val session = Session().apply {
            failure = readiness
            closeFailure = cleanup
        }
        val connection = connection { session }
        val failure = assertThrows(IllegalStateException::class.java) { connection.connect(true) }

        assertSame(readiness, failure)
        assertSame(cleanup, failure.suppressed.single())
        assertTrue(connection.snapshot().cleanupPending)
        assertThrows(IllegalStateException::class.java) { connection.connect(true) }
        session.closeFailure = null
        assertTrue(connection.stopAndClose())
        assertEquals(2, session.closes)
        assertNull(connection.snapshot().diagnosticFailure)
    }

    @Test
    fun `verification failure leaves the connected session owned and allows recheck`() {
        val session = Session().apply { ready = true }
        val connection = connection { session }
        try {
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
            session.failure = IllegalStateException("bridge unavailable")
            assertFalse(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.State.CONNECTED, connection.snapshot().state)
            assertTrue(connection.snapshot().cleanupPending)
            session.failure = null
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closes)
    }

    private fun connection(start: (Boolean) -> UrnetworkDesktopRuntimeSession) =
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(Path.of("."), "test"), startSession = start)

    private class Session : UrnetworkDesktopRuntimeSession {
        var ready = false
        var failure: Throwable? = null
        var closeFailure: Throwable? = null
        var closes = 0

        override fun isReady(): Boolean {
            failure?.let { throw it }
            return ready
        }

        override fun exitSignal() = CompletableFuture<Throwable>()

        override fun close() {
            closes++
            closeFailure?.let { throw it }
        }
    }
}
