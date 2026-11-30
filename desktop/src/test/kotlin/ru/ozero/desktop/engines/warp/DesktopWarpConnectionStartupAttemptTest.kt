package ru.ozero.desktop.engines.warp

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class DesktopWarpConnectionStartupAttemptTest {
    @Test
    fun `startup future remains active after later runtime failure`() {
        val runtimeExit = CompletableFuture<Int>()
        val session = RecordingSession()
        val connection = DesktopWarpConnection().apply {
            startupOutcomeProvider = {
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    peerHandshakeConfirmed = true,
                    onExit = runtimeExit,
                )
            }
        }

        try {
            val attempt = connection.connect(profile(), "Primary")

            assertEquals(
                DesktopEngineStartOutcome.Started,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED }
            runtimeExit.complete(1)
            awaitSnapshot(connection) { it.state == DesktopWarpConnection.State.FAILED }

            assertEquals(DesktopEngineStartOutcome.Started, attempt.getNow(null))
            assertFalse(connection.snapshot().peerHandshakeConfirmed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCount.get())
    }

    @Test
    fun `startup failure reports cleanup complete when no cleanup lease remains`() {
        val connection = DesktopWarpConnection().apply {
            startupOutcomeProvider = {
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            }
        }

        try {
            val attempt = connection.connect(profile(), "Primary")

            assertEquals(
                DesktopEngineStartOutcome.Failed(cleanupComplete = true),
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
            assertTrue(connection.stopAndClose())
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `startup failure reports pending cleanup until disconnect closes retained lease`() {
        val lease = RecordingSession()
        val connection = DesktopWarpConnection().apply {
            startupOutcomeProvider = {
                DesktopWarpConnection.StartupOutcome.Failed(
                    failure = IllegalStateException("startup failed"),
                    pendingCleanup = lease,
                )
            }
        }

        try {
            val attempt = connection.connect(profile(), "Primary")

            assertEquals(
                DesktopEngineStartOutcome.Failed(cleanupComplete = false),
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }
            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }

            assertEquals(1, lease.closeCount.get())
            assertEquals(
                DesktopEngineStartOutcome.Failed(cleanupComplete = false),
                attempt.getNow(null),
            )
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun awaitSnapshot(
        connection: DesktopWarpConnection,
        predicate: (DesktopWarpConnection.Snapshot) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (predicate(connection.snapshot())) return
            Thread.sleep(10)
        }
        assertFalse(true, "Timed out waiting for WARP snapshot: ${connection.snapshot()}")
    }

    private fun profile(): DesktopWarpProfile = when (
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile
        else -> error("Test WARP profile must parse")
    }

    private class RecordingSession : AutoCloseable {
        val closeCount = AtomicInteger()

        override fun close() {
            closeCount.incrementAndGet()
        }
    }
}
