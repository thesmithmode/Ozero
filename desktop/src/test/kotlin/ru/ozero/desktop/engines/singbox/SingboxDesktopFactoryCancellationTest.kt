package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class SingboxDesktopFactoryCancellationTest {
    @Test
    fun `cancellation during engine creation clears the failure without retaining resources`() {
        lateinit var connection: SingboxDesktopConnection
        connection = SingboxDesktopConnection {
            check(connection.cancelConnect())
            throw IOException("engine creation failed")
        }
        val profile = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],"outbounds":[{"type":"socks","server":"127.0.0.1","server_port":1080}]}""",
        )
        try {
            assertEquals(
                DesktopEngineStartOutcome.Cancelled,
                connection.connectWithOutcome(profile).get(5, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertNull(snapshot.errorMessage)
            assertNull(snapshot.diagnosticFailure)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }
}
