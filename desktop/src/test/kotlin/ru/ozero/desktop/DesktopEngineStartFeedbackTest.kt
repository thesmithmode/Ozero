package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class DesktopEngineStartFeedbackTest {
    @Test
    fun `successful and cancelled starts clear a prior error while a failed start preserves the reason`() {
        assertNull(engineStartError(DesktopEngineStartOutcome.Started, null, "fallback"))
        assertNull(engineStartError(DesktopEngineStartOutcome.Cancelled, null, "fallback"))
        for (clean in listOf(false, true)) {
            val result = DesktopEngineStartOutcome.Failed(clean, "engine message")
            assertEquals("engine message", engineStartError(result, null, "fallback"))
        }
    }

    @Test
    fun `missing outcomes and concurrent attempts select distinct engine fallbacks`() {
        val rejected = DesktopEngineStartOutcome.Rejected
        assertEquals("missing", engineStartError(null, null, "missing", rejected = "busy"))
        assertEquals("busy", engineStartError(rejected, null, "missing", rejected = "busy"))
        assertEquals("generic", engineStartError(rejected, null, "generic"))
    }

    @Test
    fun `exception takes priority and has its own safe default when the cause has no message`() {
        assertEquals("offline", engineStartError(null, IOException("offline"), "generic"))
        assertEquals("generic", engineStartError(null, IOException(), "generic"))
        assertEquals("unsafe", engineStartError(DesktopEngineStartOutcome.Started, IOException(), "generic", "unsafe"))
    }

    @Test
    fun `exception and failed outcome redact credentials URLs and control characters`() {
        val detail = "offline https://user:secret@example.test/private?token=secret\npassword=secret"
        val outcome = DesktopEngineStartOutcome.Failed(true, detail)
        for (message in listOf(
            engineStartError(null, IOException(detail), "fallback"),
            engineStartError(outcome, null, "fallback"),
        )) {
            val safe = checkNotNull(message)
            assertFalse(safe.contains("secret"))
            assertFalse(safe.contains("example.test"))
            assertFalse(safe.contains("private"))
            assertFalse(safe.contains("user"))
            assertFalse(safe.contains('\n'))
            assertTrue(safe.startsWith("offline"))
        }
        assertEquals(300, checkNotNull(engineStartError(null, IOException("word ".repeat(100)), "fallback")).length)
    }

    @Test
    fun `synchronous retry failure becomes a completed failure for the dialog cleanup callback`() {
        val failure = IOException("offline")
        var callback = false
        safeHandoverRetry { throw failure }.whenComplete { _, error ->
            callback = true
            assertEquals(failure, error)
        }
        assertTrue(callback)
    }

    @Test
    fun `only cancellation through future wrappers receives cancellation feedback`() {
        val cancelled = CancellationException("internal reason")
        val nested = CompletionException(ExecutionException(cancelled))
        for (failure in listOf(cancelled, CompletionException(cancelled), nested)) {
            assertNull(engineStartError(null, failure, "fallback"))
            assertEquals("cancelled", engineStartError(null, failure, "fallback", cancelled = "cancelled"))
        }
        val failedCleanup = IOException("cleanup failed", cancelled)
        assertEquals("cleanup failed", engineStartError(null, failedCleanup, "fallback"))
    }
}
