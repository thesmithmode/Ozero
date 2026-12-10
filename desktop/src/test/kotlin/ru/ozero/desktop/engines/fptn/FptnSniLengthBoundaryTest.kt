package ru.ozero.desktop.engines.fptn

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController

class FptnSniLengthBoundaryTest {
    @Test
    fun `253 character SNI reaches resolution while 254 characters are rejected before it`() {
        val resolutions = AtomicInteger()
        val connection = FptnDesktopConnection(
            resolveServerIpv4 = {
                resolutions.incrementAndGet()
                throw IllegalStateException("FPTN server could not be reached")
            },
        )
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
        val sniAtLimit = "a.".repeat(126) + "a"

        try {
            assertEquals(253, sniAtLimit.length)
            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                connection.connectAsync(token, server, sniAtLimit).get(2, TimeUnit.SECONDS),
            )
            assertEquals(1, resolutions.get())
            connection.disconnect()
            awaitStopped(connection)

            assertEquals(
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                connection.connectAsync(token, server, "$sniAtLimit.").get(2, TimeUnit.SECONDS),
            )
            assertEquals(1, resolutions.get())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun awaitStopped(connection: FptnDesktopConnection) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            val snapshot = connection.snapshot()
            if (snapshot.state == DesktopVpnController.State.STOPPED && !snapshot.operationPending) return
            Thread.sleep(10)
        }
        error("FPTN connection did not finish disconnect rollback: ${connection.snapshot()}")
    }
}
