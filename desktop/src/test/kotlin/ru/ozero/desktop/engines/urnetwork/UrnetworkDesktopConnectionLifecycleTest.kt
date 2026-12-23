package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkDesktopConnectionLifecycleTest {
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
    ) : UrnetworkDesktopRuntimeSession {
        val exit = CompletableFuture<Throwable>()
        var closeCalls = 0
            private set

        override fun isReady(): Boolean = true

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            closeCalls++
            if (closeCalls == 1) failFirstClose?.let { throw it }
        }
    }
}
