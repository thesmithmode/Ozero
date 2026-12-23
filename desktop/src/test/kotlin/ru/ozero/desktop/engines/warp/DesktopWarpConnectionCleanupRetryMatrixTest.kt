package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class DesktopWarpConnectionCleanupRetryMatrixTest {
    @Test
    fun `authorization and DNS failures remain actionable without exposing helper diagnostics`() {
        val cases = mapOf(
            "POLKIT_CANCELLED" to "Polkit отменён",
            "POLKIT_FAILED" to "pkexec",
            "RESOLVER_UNAVAILABLE" to "systemd-resolved",
            "RESOLVER_ACCESS_DENIED" to "D-Bus",
        )
        for ((code, hint) in cases) {
            val failure = IOException("private wrapper", LinuxHelperBrokerException("private detail", errorCode = code))
            val connection = DesktopWarpConnection(
                startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Failed(failure) },
            )
            try {
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                    connection.connect(profile(), "Helper failure").get(2, TimeUnit.SECONDS),
                )
                val snapshot = connection.snapshot()
                assertSame(failure, snapshot.diagnosticFailure)
                assertFalse(snapshot.sessionPresent)
                assertTrue(snapshot.errorMessage.orEmpty().contains(hint))
                assertFalse(snapshot.errorMessage.orEmpty().contains("private"))
                connection.clearRecoverableFailure()
                assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            } finally {
                assertTrue(connection.stopAndClose())
            }
        }
    }

    @Test
    fun `egress cleanup retains a failed lease and retry closes it exactly once`() {
        val session = FlakySession(failuresBeforeClose = 1)
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozeroWarp1",
                    upstreamHosts = listOf("198.51.100.1"),
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Cleanup retry").get(2, TimeUnit.SECONDS),
            )

            val firstFailure = assertThrows(IllegalStateException::class.java) {
                connection.closeEgressSession()
            }
            assertTrue(firstFailure.message.orEmpty().contains("Could not clean up the WARP egress lease"))
            assertTrue(connection.snapshot().sessionPresent)
            assertEquals(DesktopWarpConnection.State.FAILED, connection.snapshot().state)

            connection.closeEgressSession()
            assertFalse(connection.snapshot().sessionPresent)
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().diagnosticFailure)
            assertEquals(null, connection.observedState.value.snapshot.diagnosticFailure)
            assertEquals(2, session.closeCalls)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed start without a pending cleanup lease can be reset for another attempt`() {
        val failure = IOException("synthetic configuration failure")
        val session = FlakySession(failuresBeforeClose = 0)
        var outcome: () -> DesktopWarpConnection.StartupOutcome = {
            DesktopWarpConnection.StartupOutcome.Failed(failure)
        }
        val connection = DesktopWarpConnection(startupOutcomeProvider = { _, _ -> outcome() })

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "Retry after clean failure").get(2, TimeUnit.SECONDS),
            )
            assertEquals(DesktopWarpConnection.State.FAILED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)

            connection.clearRecoverableFailure()
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().diagnosticFailure)

            outcome = { DesktopWarpConnection.StartupOutcome.Started(session) }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Retry succeeds").get(2, TimeUnit.SECONDS),
            )
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `recoverable failure reset is ignored for active and permanently closed connections`() {
        val active = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(FlakySession(failuresBeforeClose = 0))
            },
        )
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                active.connect(profile(), "Active guard").get(2, TimeUnit.SECONDS),
            )
            active.clearRecoverableFailure()
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, active.snapshot().state)
        } finally {
            assertTrue(active.stopAndClose())
        }

        val closed = DesktopWarpConnection()
        assertTrue(closed.stopAndClose())
        closed.clearRecoverableFailure()
        assertEquals(DesktopWarpConnection.State.STOPPED, closed.snapshot().state)
        assertEquals(
            DesktopWarpConnection.StartupAttemptResult.NotStarted,
            closed.connect(profile(), "Closed guard").get(2, TimeUnit.SECONDS),
        )
    }

    private fun profile() = (
        DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        ).profile

    private class FlakySession(private var failuresBeforeClose: Int) : AutoCloseable {
        var closeCalls = 0
            private set

        override fun close() {
            closeCalls++
            if (failuresBeforeClose > 0) {
                failuresBeforeClose--
                throw IOException("synthetic cleanup failure")
            }
        }
    }
}
