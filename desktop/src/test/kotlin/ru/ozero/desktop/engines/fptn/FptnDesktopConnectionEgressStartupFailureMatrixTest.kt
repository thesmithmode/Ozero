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
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class FptnDesktopConnectionEgressStartupFailureMatrixTest {
    @Test
    fun `egress startup failure before lease acquisition reports cleaned failure`() {
        val resolutionFailure = IllegalStateException("FPTN server could not be reached")
        val resolutions = AtomicInteger()
        val connection = FptnDesktopConnection(resolveServerIpv4 = {
            resolutions.incrementAndGet()
            throw resolutionFailure
        })

        try {
            val result = connection.connectEgressAsync(token, server, "egress.example")
                .get(2, TimeUnit.SECONDS)

            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertEquals(1, resolutions.get())
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
            assertEquals(
                "Не удалось подключиться к серверу FPTN.",
                connection.snapshot().errorMessage,
            )
            assertSame(resolutionFailure, connection.snapshot().diagnosticFailure)
            assertNull(connection.activeEgressTarget())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `egress startup retains a failed pending lease and cleanup can be retried`() {
        val closeAttempts = AtomicInteger()
        val cleanupLease = AutoCloseable {
            if (closeAttempts.incrementAndGet() == 1) error("synthetic pending TUN cleanup failure")
        }
        val startupFailure = RouteConfigurationException(
            "TUN setup failed with cleanup pending",
            pendingCleanup = cleanupLease,
        )
        lateinit var connection: FptnDesktopConnection
        connection = FptnDesktopConnection(resolveServerIpv4 = {
            FptnDesktopConnection::class.java.getDeclaredField("pendingTunLease").apply {
                isAccessible = true
                set(connection, startupFailure.pendingCleanup)
            }
            throw startupFailure
        })

        val result = connection.connectEgressAsync(token, server, "egress.example")
            .get(2, TimeUnit.SECONDS)

        assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED, result)
        assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
        assertSame(startupFailure, connection.snapshot().diagnosticFailure)
        assertFalse(connection.stopAndClose())
        assertEquals(1, closeAttempts.get())

        assertTrue(connection.stopAndClose())
        assertEquals(2, closeAttempts.get())
        assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().operationPending)
    }

    private companion object {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
    }
}
