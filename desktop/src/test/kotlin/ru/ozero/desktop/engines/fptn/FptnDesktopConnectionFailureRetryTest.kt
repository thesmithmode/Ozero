package ru.ozero.desktop.engines.fptn

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnDesktopConnectionFailureRetryTest {
    @Test
    fun `clean startup failure requires disconnect rollback before retry`() {
        val resolutionAttempts = AtomicInteger()
        val resolutionFailure = IllegalStateException("FPTN server could not be reached")
        val connection = FptnDesktopConnection(
            resolveServerIpv4 = {
                resolutionAttempts.incrementAndGet()
                throw resolutionFailure
            },
        )
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)

        try {
            val firstAttempt = connection.connectAsync(token, server, "server.example")

            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                firstAttempt.get(2, TimeUnit.SECONDS),
            )
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals(
                "Не удалось подключиться к серверу FPTN.",
                connection.snapshot().errorMessage,
            )
            assertSame(resolutionFailure, connection.snapshot().diagnosticFailure)
            assertFalse(connection.markVerified())
            assertNull(connection.activeEgressTarget())

            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                connection.connectAsync(token, server, "server.example").get(2, TimeUnit.SECONDS),
            )
            assertEquals(1, resolutionAttempts.get())

            connection.disconnect()
            awaitStopped(connection)

            assertNull(connection.snapshot().errorMessage)
            assertNull(connection.snapshot().diagnosticFailure)
            assertFalse(connection.markVerified())

            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                connection.connectAsync(token, server, "server.example").get(2, TimeUnit.SECONDS),
            )
            assertEquals(2, resolutionAttempts.get())
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun awaitStopped(connection: FptnDesktopConnection) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            val snapshot = connection.snapshot()
            if (snapshot.state == DesktopVpnController.State.STOPPED && !snapshot.operationPending) return
            TimeUnit.MILLISECONDS.sleep(1)
        }
        throw AssertionError("FPTN connection did not finish disconnect rollback: ${connection.snapshot()}")
    }
}
