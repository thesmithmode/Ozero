package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider

class DesktopWarpLinuxExitLeaseTest {
    @Test
    fun `completed Linux helper signal retains the lease until cleanup succeeds`() {
        val exit = CompletableFuture<Int>().apply { complete(0) }
        val stops = AtomicInteger()
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY"),
            exit,
        ) {
            if (stops.incrementAndGet() == 1) throw LinuxHelperBrokerException("stop denied")
        }
        val connection = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(
                LinuxWarpSessionProvider.LinuxWarpSession(lease),
                peerHandshakeConfirmed = true,
            )
        })

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                connection.connect(profile(), "Early exit").get(5, TimeUnit.SECONDS),
            )
            val failed = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, failed.state)
            assertTrue(failed.errorMessage.orEmpty().contains("helper stopped unexpectedly"))
            assertTrue(failed.sessionPresent)
            assertFalse(failed.peerHandshakeConfirmed)
            assertFalse(connection.stopAndClose())
            assertTrue(connection.snapshot().sessionPresent)
            assertTrue(connection.snapshot().diagnosticFailure is IOException)
            assertTrue(connection.stopAndClose())
            assertFalse(connection.snapshot().sessionPresent)
            assertEquals(2, stops.get())
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `late exceptional Linux helper signal publishes failure and releases only on disconnect`() = runBlocking {
        val exit = CompletableFuture<Int>()
        val failure = IllegalStateException("helper transport closed")
        val stops = AtomicInteger()
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY"),
            exit,
        ) { stops.incrementAndGet() }
        val session = LinuxWarpSessionProvider.LinuxWarpSession(lease)
        val connection = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Started(
                session, peerHandshakeConfirmed = true, onExit = session.onExit,
            )
        })

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Late exit").get(5, TimeUnit.SECONDS),
            )
            assertTrue(connection.markVerified())
            exit.completeExceptionally(failure)
            val failed = withTimeout(5_000) {
                connection.observedState.first {
                    it.snapshot.state == DesktopWarpConnection.State.FAILED && it.snapshot.errorMessage != null
                }.snapshot
            }
            assertSame(failure, failed.diagnosticFailure)
            assertTrue(failed.sessionPresent)
            assertFalse(failed.peerHandshakeConfirmed)
            assertEquals(0, stops.get())
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
                connection.connect(profile(), "Premature retry").get(5, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()
            assertEquals(1, stops.get())
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
        }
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
}
