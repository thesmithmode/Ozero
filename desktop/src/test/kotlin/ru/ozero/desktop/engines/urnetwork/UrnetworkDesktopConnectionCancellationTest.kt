package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkDesktopConnectionCancellationTest {
    @Test
    fun `disconnect cancels in-flight egress preparation and closes a late target`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-egress-cancel-")
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        var tunnelClosed = false
        val tunnel = object : PacketTunnelDevice {
            override val name = "ozero-urnet"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                tunnelClosed = true
            }
        }
        val metadata = UrnetworkDesktopEgressMetadata(
            "ozero-urnet", listOf("10.88.0.2/32", "fd88::2/128"), 1500,
            listOf(
                UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
                UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
            ),
        )
        val target = UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ -> error("must not start") }
        val connection = UrnetworkDesktopConnection(
            UrnetworkDesktopHostAdapter(directory, "test"),
            prepareTarget = { _, _ ->
                entered.countDown()
                try {
                    release.await()
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    release.await()
                }
                target
            },
        )
        try {
            val attempt = CompletableFuture.supplyAsync { connection.prepareEgressTarget(true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(UrnetworkDesktopConnection.State.STARTING, connection.snapshot().state)
            val stopping = CompletableFuture.runAsync { connection.disconnect() }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            assertFalse(stopping.isDone)
            assertFalse(connection.startupCleanupComplete())
            release.countDown()
            stopping.get(5, TimeUnit.SECONDS)
            assertTrue(runCatching { attempt.get(5, TimeUnit.SECONDS) }.isFailure)
            assertTrue(tunnelClosed)
            assertTrue(connection.startupCleanupComplete())
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        } finally {
            release.countDown()
            connection.stopAndClose()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `verification is available only after a session connects and resets on disconnect`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-verified-test-")
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) {
            FakeRuntimeSession()
        }

        try {
            assertFalse(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(termsAccepted = true))
            assertEquals(UrnetworkDesktopConnection.State.CONNECTED, connection.snapshot().state)
            assertTrue(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.State.VERIFIED, connection.snapshot().state)

            connection.disconnect()

            assertFalse(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cancel during startup returns stopped without surfacing startup failure`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-cancel-test-")
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val connection = UrnetworkDesktopConnection(adapter) {
            entered.countDown()
            try {
                CountDownLatch(1).await()
            } catch (failure: InterruptedException) {
                interrupted.countDown()
                throw failure
            }
            error("startup should have been interrupted")
        }

        try {
            val attempt = CompletableFuture.supplyAsync { connection.connect(termsAccepted = true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            assertTrue(interrupted.await(1, TimeUnit.SECONDS))

            assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, snapshot.state)
            assertEquals(null, snapshot.failure)
            assertEquals(null, snapshot.diagnosticFailure)
            assertTrue(connection.startupCleanupComplete())
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cancelled startup closes a session returned after interruption`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-late-cancel-")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var closed = 0
        val session = object : UrnetworkDesktopRuntimeSession {
            override fun isReady() = true
            override fun exitSignal() = CompletableFuture<Throwable>()
            override fun close() {
                closed++
            }
        }
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) {
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                // A native startup can return a session despite cancellation.
            }
            session
        }
        try {
            val attempt = CompletableFuture.supplyAsync { connection.connect(termsAccepted = true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CANCELLED, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(1, closed)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.cancelConnect())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `failed snapshot exposes retained cleanup but not clean startup failure`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-failed-snapshot-test-")
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val cleanFailure = UrnetworkDesktopConnection(adapter) {
            error("synthetic startup failure")
        }
        var retainedCleanupClosed = false
        val retainedCleanup = AutoCloseable { retainedCleanupClosed = true }
        val retainedFailure = UrnetworkDesktopConnection(adapter) {
            throw UrnetworkStartupCleanupException(IllegalStateException("synthetic cleanup failure"), retainedCleanup)
        }

        try {
            assertTrue(runCatching { cleanFailure.connect(termsAccepted = true) }.isFailure)
            assertEquals(UrnetworkDesktopConnection.State.FAILED, cleanFailure.snapshot().state)
            assertFalse(cleanFailure.snapshot().cleanupPending)

            assertTrue(runCatching { retainedFailure.connect(termsAccepted = true) }.isFailure)
            assertEquals(UrnetworkDesktopConnection.State.FAILED, retainedFailure.snapshot().state)
            assertTrue(retainedFailure.snapshot().cleanupPending)
            assertTrue(retainedFailure.stopAndClose())
            assertTrue(retainedCleanupClosed)

            assertFalse(
                UrnetworkDesktopConnection.Snapshot(
                    state = UrnetworkDesktopConnection.State.FAILED,
                    failure = "synthetic startup failure",
                ).cleanupPending,
            )
        } finally {
            assertTrue(cleanFailure.stopAndClose())
            assertTrue(retainedFailure.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    private class FakeRuntimeSession : UrnetworkDesktopRuntimeSession {
        private val exit = CompletableFuture<Throwable>()

        override fun isReady() = true

        override fun exitSignal() = exit

        override fun close() = Unit
    }
}
