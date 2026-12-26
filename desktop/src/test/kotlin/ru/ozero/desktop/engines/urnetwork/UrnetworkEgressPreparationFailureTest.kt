package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkEgressPreparationFailureTest {
    @Test
    fun `cancelled preparation retains a failed close until disconnect retries`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-egress-retry-")
        var closes = 0
        val tunnel = object : PacketTunnelDevice {
            override val name = "ozero-urnet"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                if (++closes == 1) throw IOException("tunnel busy")
            }
        }
        val metadata = UrnetworkDesktopEgressMetadata(
            "ozero-urnet",
            listOf("10.88.0.2/32", "fd88::2/128"),
            1500,
            listOf(
                UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.9"),
                UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::9"),
            ),
        )
        val target = UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ -> error("must not start") }
        lateinit var connection: UrnetworkDesktopConnection
        connection = UrnetworkDesktopConnection(
            UrnetworkDesktopHostAdapter(directory, "test"),
            prepareTarget = { _, _ ->
                connection.disconnect()
                target
            },
        )
        try {
            val failure = assertThrows(IOException::class.java) { connection.prepareEgressTarget(true) }
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.FAILED, snapshot.state)
            assertSame(failure, snapshot.diagnosticFailure)
            assertTrue(snapshot.cleanupPending)
            assertEquals(1, closes)
            assertThrows(IllegalStateException::class.java) { connection.connect(true) }
            assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }

            connection.disconnect()

            assertEquals(2, closes)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().cleanupPending)
            assertEquals(null, connection.snapshot().diagnosticFailure)
        } finally {
            connection.stopAndClose()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `preparation failure releases admission for a subsequent attempt`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-prepare-retry-")
        val failure = IOException("preparation failed")
        var attempts = 0
        lateinit var connection: UrnetworkDesktopConnection
        connection = UrnetworkDesktopConnection(
            UrnetworkDesktopHostAdapter(directory, "test"),
            prepareTarget = { _, _ ->
                attempts++
                if (attempts == 2) {
                    val duringRetry = connection.snapshot()
                    assertEquals(UrnetworkDesktopConnection.State.STARTING, duringRetry.state)
                    assertEquals(null, duringRetry.failure)
                    assertEquals(null, duringRetry.diagnosticFailure)
                }
                throw failure
            },
        )
        try {
            repeat(2) {
                val thrown = assertThrows(IOException::class.java) { connection.prepareEgressTarget(true) }
                assertSame(failure, thrown)
                assertFalse(connection.snapshot().cleanupPending)
                assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
                assertSame(failure, connection.snapshot().diagnosticFailure)
            }
            assertEquals(2, attempts)
            connection.disconnect()
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().failure)
            assertEquals(null, connection.snapshot().diagnosticFailure)
        } finally {
            connection.stopAndClose()
            directory.toFile().deleteRecursively()
        }
    }
}
