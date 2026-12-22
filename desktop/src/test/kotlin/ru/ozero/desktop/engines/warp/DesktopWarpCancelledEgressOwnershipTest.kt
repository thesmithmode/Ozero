package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpCancelledEgressOwnershipTest {
    @Test
    fun `cancelled started egress retains failed cleanup until explicit retry`() {
        val closes = AtomicInteger()
        val failure = IOException("lease close failed")
        lateinit var connection: DesktopWarpConnection
        connection = DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ ->
            assertTrue(connection.cancelConnect())
            DesktopWarpConnection.StartupOutcome.Started(
                session = AutoCloseable {
                    if (closes.incrementAndGet() == 1) throw failure
                },
                interfaceName = "ozeroCancelled",
                upstreamHosts = listOf("198.51.100.1"),
            )
        })
        try {
            val result = connection.connectEgressOnly(profile(), "Cancelled").get(5, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending, result)
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
            assertTrue(snapshot.sessionPresent)
            assertFalse(snapshot.operationPending)
            assertSame(failure, snapshot.diagnosticFailure)
            assertNull(connection.egressTarget())
            assertFalse(connection.cancelConnect())
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
                connection.connectEgressOnly(profile(), "Blocked").get(5, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()
            assertEquals(2, closes.get())
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun profile(): DesktopWarpProfile {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        check(parsed is DesktopWarpProfileResult.Parsed)
        return parsed.profile
    }
}
