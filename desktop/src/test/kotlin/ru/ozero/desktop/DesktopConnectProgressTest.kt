package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class DesktopConnectProgressTest {
    @TempDir
    lateinit var directory: Path

    private val logs by lazy { DesktopLogStore(directory.resolve("connect.log")) }

    private fun attempt(engine: String = "OPERA") = DesktopConnectProgress(engine, logs::append, logs::appendFailure)

    @Test
    fun `sync and async failures keep the original exception and log sanitized causes with the phase`() {
        val sync = IOException("password=private-value")
        assertSame(sync, assertThrows(IOException::class.java) { attempt().trace { throw sync } })
        val pending = CompletableFuture<DesktopEngineStartOutcome>()
        val async = IllegalStateException("https://example.org/?secret=hidden", sync)
        val progress = attempt()
        assertSame(pending, progress.trace { pending })
        progress.advance(DesktopConnectPhase.STARTING)
        pending.completeExceptionally(async)
        assertSame(async, assertThrows(CompletionException::class.java) { pending.join() }.cause)

        val text = logs.readRecent().joinToString("\n")
        assertTrue("phase=PREPARING outcome=failed" in text)
        assertTrue("phase=STARTING outcome=failed" in text)
        assertTrue("caused by: java.io.IOException" in text)
        assertFalse("private-value" in text || "hidden" in text || "example.org" in text)
    }

    @Test
    fun `only typed codes and known engine names reach phase events`() {
        val failure = DesktopEngineStartOutcome.Failed(true, "private message", "DNS_SETUP_FAILED")
        attempt().trace { CompletableFuture.completedFuture(failure) }
        attempt("private-engine").trace { CompletableFuture.completedFuture(failure.copy(errorCode = "PRIVATE_CODE")) }
        val text = logs.readRecent().joinToString("\n")
        assertTrue("[Opera Proxy] connect phase=PREPARING outcome=failed code=DNS_SETUP_FAILED cleanup=true" in text)
        assertTrue("[Auto] connect phase=PREPARING outcome=failed code=START_FAILED" in text)
        assertFalse(text.contains("private", ignoreCase = true))
    }

    @Test
    fun `known long authorization failures survive opaque token filtering`() {
        val denied = DesktopEngineStartOutcome.Failed(true, "private", "AUTH_AGENT_AUTHENTICATION_FAILED")
        val progress = attempt()
        progress.trace {
            progress.advance(DesktopConnectPhase.ROUTES)
            CompletableFuture.completedFuture(denied)
        }
        assertTrue(logs.readRecent().any { "phase=ROUTES outcome=failed code=AUTH_AGENT_AUTH_FAILED" in it })
    }

    @Test
    fun `repeated cancellation is recorded once for the same attempt`() {
        val progress = attempt()
        val pending = progress.trace { CompletableFuture<DesktopEngineStartOutcome>() }
        progress.requestCancellation()
        progress.requestCancellation()
        pending.complete(DesktopEngineStartOutcome.Cancelled)
        val messages = logs.readRecent()
        assertEquals(1, messages.count { "outcome=cancel_requested" in it })
        assertEquals(1, messages.count { "outcome=cancelled" in it })
        assertTrue(progress.cancelling)
    }

    @Test
    fun `an old cancellation cannot replace the phase of the next attempt`() {
        val old = attempt()
        val pending = old.trace { CompletableFuture<DesktopEngineStartOutcome>() }
        val current = attempt()
        val next = current.trace { CompletableFuture<DesktopEngineStartOutcome>() }
        current.advance(DesktopConnectPhase.ROUTES)
        old.requestCancellation()
        pending.completeExceptionally(CompletionException(CancellationException()))
        assertEquals(DesktopConnectPhase.ROUTES, current.phase)
        assertFalse(current.cancelling)
        current.advance(DesktopConnectPhase.VERIFYING)
        next.complete(DesktopEngineStartOutcome.Started)
        attempt().trace { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled) }
        attempt().trace { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected) }

        val allLines = logs.readRecent()
        val lines = allLines.filter { "connect phase=" in it }
        val proofLines = allLines.filter { " proof run=" in it }
        assertEquals(12, proofLines.size)
        assertTrue(proofLines.all { "engineId=OPERA policyEngine=none path=unknown" in it })
        assertEquals(4, proofLines.map { it.substringAfter("attempt=").substringBefore(' ') }.distinct().size)
        val attempts = lines.map { it.substringAfter("attempt=").substringBefore(' ') }
        assertEquals(4, attempts.distinct().size)
        assertTrue(lines.all { it.substringAfter("elapsedMs=").toLong() >= 0 })
        assertEquals(2, lines.count { "outcome=cancelled" in it })
        assertTrue(lines.any { "phase=VERIFYING outcome=completed" in it })
        assertTrue(lines.any { "outcome=rejected" in it })
        assertFalse(lines.any { "ERROR" in it })
    }
}
