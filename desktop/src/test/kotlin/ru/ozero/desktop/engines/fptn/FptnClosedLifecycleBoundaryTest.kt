package ru.ozero.desktop.engines.fptn

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnClosedLifecycleBoundaryTest {
    @Test
    fun `closed idle connection remains disconnected across repeated public shutdown calls`() {
        val connection = FptnDesktopConnection.forTesting(
            tunInterfaceExists = { error("Unexpected probe") },
            runnerStarter = { _, _, _, _, _ -> error("Unexpected native startup") },
        )
        try {
            assertTrue(connection.stopAndClose())
            assertTrue(connection.disconnectAndWait())
            connection.disconnect()
            assertTrue(connection.stopAndClose())
            assertFalse(connection.cancelConnect())
            assertFalse(connection.markVerified())
            assertNull(connection.activeEgressTarget())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            val token = FptnDesktopToken(1, "fixture", "fixture", emptyList())
            val server = FptnDesktopServer("fixture", "server.example.invalid", 443, "fixture", null)
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED,
                connection.connectAsync(token, server, "fixture.example.invalid").get(2, TimeUnit.SECONDS),
            )
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }
}
