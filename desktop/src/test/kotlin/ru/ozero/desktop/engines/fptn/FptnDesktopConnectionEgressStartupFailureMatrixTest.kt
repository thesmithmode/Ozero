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
    fun `automatic egress tries each unresolved endpoint then preserves the final failure`() {
        val calls = mutableListOf<String>()
        val failures = mutableListOf<RouteConfigurationException>()
        val connection = FptnDesktopConnection(resolveServerIpv4 = { host ->
            calls += host
            throw RouteConfigurationException("Unreachable offline fixture").also(failures::add)
        })
        try {
            val result = connection.connectEgressAsync(
                token, listOf(server, server.copy(host = "second.example")), "egress.example",
            ).get(3, TimeUnit.SECONDS)
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertEquals(listOf("server.example", "second.example"), calls)
            val snapshot = connection.snapshot()
            assertEquals(DesktopVpnController.State.FAILED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertEquals("Не удалось подключиться к серверу FPTN.", snapshot.errorMessage)
            assertTrue(snapshot.diagnosticFailure is FptnRetryableEndpointFailure)
            assertSame(failures.last(), snapshot.diagnosticFailure?.cause)
            assertNull(connection.activeEgressTarget())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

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

    @Test
    fun `Auto never retries when a previous exact lease is still owned`() {
        val attempts = AtomicInteger()
        val cleanup = AtomicInteger()
        lateinit var connection: FptnDesktopConnection
        connection = FptnDesktopConnection.forTesting(
            runnerStarter = { _, _, _, _, _ ->
                attempts.incrementAndGet()
                FptnDesktopConnection::class.java.getDeclaredField("pendingTunLease").apply {
                    isAccessible = true
                    set(connection, AutoCloseable { cleanup.incrementAndGet() })
                }
                throw FptnRetryableEndpointFailure("FPTN server could not be reached")
            },
        )
        try {
            val result = connection.connectEgressAsync(token, listOf(server, server.copy(port = 8443)), "example.org")
                .get(3, TimeUnit.SECONDS)
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED, result)
            assertEquals(1, attempts.get())
            assertEquals(0, cleanup.get())
            assertTrue(connection.disconnectAndWait())
            assertEquals(1, cleanup.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `Auto does not retry a non endpoint helper failure`() {
        val attempts = AtomicInteger()
        val failure = RouteConfigurationException("Synthetic helper denial")
        val connection = FptnDesktopConnection.forTesting(
            runnerStarter = { _, _, _, _, _ ->
                attempts.incrementAndGet()
                throw failure
            },
        )
        try {
            val result = connection.connectEgressAsync(token, listOf(server, server.copy(port = 8443)), "example.org")
                .get(3, TimeUnit.SECONDS)
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertSame(failure, connection.snapshot().diagnosticFailure)
            assertEquals(1, attempts.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private companion object {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
    }
}
