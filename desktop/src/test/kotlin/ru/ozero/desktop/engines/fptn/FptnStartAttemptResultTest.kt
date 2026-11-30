package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class FptnStartAttemptResultTest {
    @Test
    fun `invalid startup configuration reports a clean failure without scheduling resources`() {
        val connection = FptnDesktopConnection()
        val token = FptnDesktopToken(1, "user", "secret", emptyList())
        val server = FptnDesktopServer("test", "vpn.example", 443, "0123456789abcdef", null)

        try {
            val outcome = connection.connectAsync(token, server, "invalid/sni").get(1, TimeUnit.SECONDS)
            assertTrue(outcome is DesktopEngineStartOutcome.Failed)
            assertTrue((outcome as DesktopEngineStartOutcome.Failed).cleanupComplete)
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `startup failure with full cleanup is safe to retry`() {
        val completion = FptnStartAttemptCompletion()
        completion.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = true))
        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = true),
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }

    @Test
    fun `startup failure retains cleanup disposition when a lease remains`() {
        val completion = FptnStartAttemptCompletion()
        completion.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = false))
        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = false),
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }

    @Test
    fun `active is a separate result from later runtime failure state`() {
        val completion = FptnStartAttemptCompletion()
        assertFalse(completion.future.isDone)

        completion.active()
        completion.complete(DesktopEngineStartOutcome.Failed(cleanupComplete = false))

        assertEquals(
            DesktopEngineStartOutcome.Started,
            completion.future.get(1, TimeUnit.SECONDS),
        )
    }
}
