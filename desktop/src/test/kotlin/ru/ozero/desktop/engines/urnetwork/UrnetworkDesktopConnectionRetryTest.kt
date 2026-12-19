package ru.ozero.desktop.engines.urnetwork

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkDesktopConnectionRetryTest {
    @Test
    fun `recursive startup is rejected before creating a second session`(@TempDir directory: Path) {
        lateinit var connection: UrnetworkDesktopConnection
        val session = FakeSession()
        connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) {
            val failure = assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertEquals("URnetwork is already starting or connected", failure.message)
            session
        }
        assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(true))
        assertTrue(connection.stopAndClose())
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `clean startup failure can be retried without a cleanup lease`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-clean-retry-")
        val session = FakeSession()
        var startCalls = 0
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) {
            startCalls++
            if (startCalls == 1) throw IllegalStateException("synthetic clean startup failure")
            session
        }

        try {
            assertThrows(IllegalStateException::class.java) { connection.connect(termsAccepted = true) }
            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
            assertFalse(connection.snapshot().cleanupPending)

            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(termsAccepted = true))
            assertEquals(2, startCalls)
            assertTrue(connection.markVerified())
            assertEquals(UrnetworkDesktopConnection.State.VERIFIED, connection.snapshot().state)

            connection.disconnect()

            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(1, session.closeCalls)
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `disconnect retains failed session close and retries ownership cleanup`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-disconnect-retry-")
        val session = FakeSession(failFirstClose = true)
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test")) { session }

        try {
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, connection.connect(termsAccepted = true))
            val exitSignal = connection.exitSignal()

            assertThrows(IllegalStateException::class.java) { connection.disconnect() }

            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
            assertTrue(connection.snapshot().cleanupPending)
            assertEquals(exitSignal, connection.exitSignal())

            connection.disconnect()

            assertEquals(2, session.closeCalls)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().cleanupPending)
            assertEquals(null, connection.exitSignal())
        } finally {
            assertTrue(connection.stopAndClose())
            directory.toFile().deleteRecursively()
        }
    }

    private class FakeSession(
        private val failFirstClose: Boolean = false,
    ) : UrnetworkDesktopRuntimeSession {
        private val exit = CompletableFuture<Throwable>()
        var closeCalls = 0
            private set

        override fun isReady(): Boolean = true

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            closeCalls++
            if (failFirstClose && closeCalls == 1) error("synthetic session cleanup failure")
        }
    }
}
