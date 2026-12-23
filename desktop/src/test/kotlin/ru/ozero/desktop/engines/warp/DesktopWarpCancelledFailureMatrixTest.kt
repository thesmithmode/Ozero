package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class DesktopWarpCancelledFailureMatrixTest {
    @ParameterizedTest(name = "egress={0}, cleanup={1}")
    @MethodSource("cases")
    fun `cancelled failed startup settles only after pending cleanup`(egress: Boolean, cleanup: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val cleanupFailure = IOException("cleanup pending")
        val pending = if (cleanup == "none") {
            null
        } else {
            AutoCloseable {
                if (closes.incrementAndGet() == 1 && cleanup == "retry") throw cleanupFailure
            }
        }
        fun start(): DesktopWarpConnection.StartupOutcome {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            return DesktopWarpConnection.StartupOutcome.Failed(IOException("startup"), pending)
        }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> start() },
            egressStartupOutcomeProvider = { _, _ -> start() },
        )
        try {
            val attempt = if (egress) {
                connection.connectEgressOnly(profile(), "Egress")
            } else {
                connection.connect(profile(), "Tunnel")
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            val retained = cleanup == "retry"
            assertEquals(
                if (retained) {
                    DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending
                } else {
                    DesktopWarpConnection.StartupAttemptResult.Cancelled
                },
                attempt.get(5, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            assertFalse(snapshot.operationPending)
            assertEquals(retained, snapshot.sessionPresent)
            assertEquals(
                if (retained) DesktopWarpConnection.State.FAILED else DesktopWarpConnection.State.STOPPED,
                snapshot.state,
            )
            if (retained) {
                assertEquals(cleanupFailure, snapshot.diagnosticFailure)
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.NotStarted,
                    connection.connect(profile(), "Blocked").get(5, TimeUnit.SECONDS),
                )
            } else {
                assertNull(snapshot.diagnosticFailure)
                assertNull(snapshot.errorMessage)
            }
            assertTrue(connection.stopAndClose())
            val expectedCloses = if (retained) {
                2
            } else if (pending == null) {
                0
            } else {
                1
            }
            assertEquals(expectedCloses, closes.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    private fun profile(): DesktopWarpProfile = when (
        val parsed = DesktopWarpProfile.parse(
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
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile
        else -> error("Test WARP profile must parse")
    }

    companion object {
        @JvmStatic
        fun cases() = listOf(false, true).flatMap { egress ->
            listOf("none", "success", "retry").map { Arguments.of(egress, it) }
        }
    }
}
