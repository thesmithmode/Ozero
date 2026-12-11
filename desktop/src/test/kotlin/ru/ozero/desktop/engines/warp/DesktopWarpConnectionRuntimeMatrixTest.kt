package ru.ozero.desktop.engines.warp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpConnectionRuntimeMatrixTest {
    @Test
    fun `verification is accepted only for a settled active session and only once`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = RecordingSession()
        val connection = DesktopWarpConnection().apply {
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session)
            }
        }

        try {
            assertFalse(connection.markVerified())
            val attempt = connection.connect(profile(), "Matrix")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(connection.markVerified())
            release.countDown()

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt.get(3, TimeUnit.SECONDS))
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())
            assertEquals(DesktopWarpConnection.State.VERIFIED, connection.snapshot().state)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCalls.get())
    }

    @Test
    fun `egress startup without interface identity rolls back published session`() {
        val session = RecordingSession()
        val connection = DesktopWarpConnection().apply {
            egressStartupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) }
        }

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertFalse(snapshot.sessionPresent)
            assertNull(snapshot.activeProfileName)
            assertTrue(snapshot.diagnosticFailure?.message.orEmpty().contains("interface identity"))
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCalls.get())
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
            PersistentKeepalive = 25
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile
        else -> error("Test WARP profile must parse")
    }

    private class RecordingSession : AutoCloseable {
        val closeCalls = AtomicInteger()

        override fun close() {
            closeCalls.incrementAndGet()
        }
    }
}
