package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopConnectionLifecycleTest {
    @Test
    fun `exceptional and cancelled exit signals produce failed snapshots`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-exit-signals-")
        val cause = IllegalStateException("private provider detail")
        try {
            for (cancelled in listOf(false, true)) {
                assertFailedExitSnapshot(directory, cause, cancelled)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun assertFailedExitSnapshot(directory: java.nio.file.Path, cause: Throwable, cancelled: Boolean) {
        val session = FakeRuntimeSession()
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) { session }
        try {
            connection.connect(true)
            if (cancelled) session.exit.cancel(false) else session.exit.completeExceptionally(cause)
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.FAILED, snapshot.state)
            assertEquals("URnetwork connection ended unexpectedly", snapshot.failure)
            assertTrue(snapshot.cleanupPending)
            if (cancelled) {
                assertTrue(snapshot.diagnosticFailure is CancellationException)
            } else {
                assertSame(cause, snapshot.diagnosticFailure)
            }
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `verified session exit is reported safely and remains owned until cleanup`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-verified-exit-")
        val session = FakeRuntimeSession()
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) { session }
        val cause = IllegalStateException("private provider detail")
        try {
            connection.connect(true)
            assertTrue(connection.markVerified())
            session.exit.complete(cause)
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.FAILED, snapshot.state)
            assertEquals("URnetwork connection ended unexpectedly", snapshot.failure)
            assertSame(cause, snapshot.diagnosticFailure)
            assertTrue(snapshot.cleanupPending)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `exit during normal disconnect does not become a failure`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-close-exit-")
        lateinit var connection: UrnetworkDesktopConnection
        var duringClose: UrnetworkDesktopConnection.Snapshot? = null
        val session = FakeRuntimeSession(exitOnClose = true) { duringClose = connection.snapshot() }
        connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) { session }
        try {
            connection.connect(true)
            connection.disconnect()
            assertEquals(UrnetworkDesktopConnection.State.STOPPING, duringClose?.state)
            assertEquals(null, duringClose?.failure)
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, snapshot.state)
            assertEquals(null, snapshot.failure)
            assertEquals(null, snapshot.diagnosticFailure)
            assertFalse(snapshot.cleanupPending)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `late exit from old session cannot affect new session`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-old-exit-")
        val old = FakeRuntimeSession()
        val current = FakeRuntimeSession()
        var starts = 0
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) {
            if (starts++ == 0) old else current
        }
        try {
            connection.connect(true)
            connection.disconnect()
            connection.connect(true)
            assertTrue(connection.markVerified())
            old.exit.complete(IllegalStateException("old exit"))
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.VERIFIED, snapshot.state)
            assertEquals(null, snapshot.failure)
            assertEquals(null, snapshot.diagnosticFailure)
            assertTrue(snapshot.cleanupPending)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `session that exited before verification cannot be verified`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-exit-test-")
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val session = FakeRuntimeSession()
        val connection = UrnetworkDesktopConnection(adapter) { session }
        try {
            connection.connect(true)
            session.exit.complete(IllegalStateException("session exited"))
            assertFalse(connection.markVerified())
            assertTrue(connection.snapshot().cleanupPending)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `unready session is closed before retrying connection`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-unready-test-")
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val unready = FakeRuntimeSession(ready = false)
        val ready = FakeRuntimeSession()
        var starts = 0
        val connection = UrnetworkDesktopConnection(adapter) {
            if (starts++ == 0) unready else ready
        }
        try {
            val failure = assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertEquals("URnetwork packet bridge is not ready", failure.message)
            assertEquals(1, unready.closeCalls)
            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
            assertFalse(connection.snapshot().cleanupPending)
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
            assertTrue(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.State.VERIFIED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
        assertEquals(1, ready.closeCalls)
    }

    @Test
    fun `unready session cleanup failure retains ownership until retry`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-unready-cleanup-test-")
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val closeFailure = IllegalStateException("close failed")
        val unready = FakeRuntimeSession(failFirstClose = closeFailure, ready = false)
        var starts = 0
        val connection = UrnetworkDesktopConnection(adapter) {
            starts++
            unready
        }
        try {
            val failure = assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertEquals(listOf(closeFailure), failure.suppressed.toList())
            assertTrue(connection.snapshot().cleanupPending)
            assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertEquals(1, starts)
            assertTrue(connection.stopAndClose())
            assertEquals(2, unready.closeCalls)
            assertFalse(connection.snapshot().cleanupPending)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `retained startup cleanup blocks retry until cleanup succeeds`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-retry-start-test-")
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        var startCalls = 0
        var cleanupCalls = 0
        val session = FakeRuntimeSession()
        val startupFailure = IllegalStateException("startup cleanup pending")
        val connection = UrnetworkDesktopConnection(adapter) {
            startCalls++
            if (startCalls == 1) {
                throw UrnetworkStartupCleanupException(
                    startupFailure,
                    AutoCloseable { cleanupCalls++ },
                )
            }
            session
        }

        try {
            assertThrows(UrnetworkStartupCleanupException::class.java) {
                connection.connect(termsAccepted = true)
            }
            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
            assertTrue(connection.snapshot().cleanupPending)
            assertFalse(connection.startupCleanupComplete())
            assertThrows(IllegalStateException::class.java) {
                connection.connect(termsAccepted = true)
            }
            assertEquals(1, startCalls)

            assertTrue(connection.stopAndClose())
            assertEquals(1, cleanupCalls)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertTrue(connection.startupCleanupComplete())
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(termsAccepted = true))
            assertEquals(2, startCalls)
            connection.disconnect()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `session close failure remains owned and exit signal is cleared after cleanup retry`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-retry-disconnect-test-")
        val adapter = UrnetworkDesktopHostAdapter(directory, "test")
        val closeFailure = IllegalStateException("session close failed")
        val session = FakeRuntimeSession(failFirstClose = closeFailure)
        val connection = UrnetworkDesktopConnection(adapter) { session }

        try {
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(termsAccepted = true))
            val exitSignal = connection.exitSignal()
            assertTrue(exitSignal != null)
            val unexpectedExit = IllegalStateException("session exited")
            session.exit.complete(unexpectedExit)
            assertEquals(unexpectedExit, exitSignal?.getNow(null))
            assertFalse(connection.stopAndClose())

            val failedSnapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.FAILED, failedSnapshot.state)
            assertTrue(failedSnapshot.cleanupPending)
            assertEquals(closeFailure.message, failedSnapshot.failure)
            assertEquals(closeFailure.message, failedSnapshot.diagnosticFailure?.message)

            assertTrue(connection.stopAndClose())
            assertEquals(2, session.closeCalls)
            val recovered = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, recovered.state)
            assertFalse(recovered.cleanupPending)
            assertEquals(null, recovered.failure)
            assertEquals(null, recovered.diagnosticFailure)
            assertEquals(null, connection.exitSignal())
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    private class FakeRuntimeSession(
        private val failFirstClose: Throwable? = null,
        private val ready: Boolean = true,
        private val exitOnClose: Boolean = false,
        private val onClose: () -> Unit = {},
    ) : UrnetworkDesktopRuntimeSession {
        val exit = CompletableFuture<Throwable>()
        var closeCalls = 0
            private set

        override fun isReady(): Boolean = ready && !exit.isDone && closeCalls == 0

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            closeCalls++
            if (exitOnClose) exit.complete(IllegalStateException("closed"))
            onClose()
            if (closeCalls == 1) failFirstClose?.let { throw it }
        }
    }
}
