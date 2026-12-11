package ru.ozero.desktop.engines.fptn

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnConnectionSniAdmissionMatrixTest {
    @Test
    fun `all connect entry points reject malformed SNI before scheduling or DNS`() {
        val resolutions = AtomicInteger()
        val connection = FptnDesktopConnection(
            resolveServerIpv4 = {
                resolutions.incrementAndGet()
                error("Malformed SNI must be rejected before resolution")
            },
        )
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
        val invalidSniValues = listOf(
            "",
            ".example",
            "example.",
            "example_test",
            "bad name",
            "name!",
            "a..b",
            "a.-b",
            "a-.b",
            "${"a".repeat(64)}.example",
        )

        try {
            invalidSniValues.forEach { sni ->
                assertThrows(IllegalArgumentException::class.java) {
                    connection.connect(token, server, sni)
                }
                assertEquals(
                    FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                    connection.connectAsync(token, server, sni).get(1, TimeUnit.SECONDS),
                )
                assertEquals(
                    FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                    connection.connectEgressAsync(token, server, sni).get(1, TimeUnit.SECONDS),
                )
                assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
                assertFalse(connection.snapshot().operationPending)
                assertNull(connection.snapshot().errorMessage)
                assertNull(connection.snapshot().diagnosticFailure)
            }
            assertEquals(0, resolutions.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }
}
