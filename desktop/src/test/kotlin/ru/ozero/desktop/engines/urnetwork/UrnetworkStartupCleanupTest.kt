package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkStartupCleanupTest {
    @Test
    fun `managed tunnel forwards its packet contract and runs owned cleanup`() {
        val device = RecordingTunnel()
        var cleanupCalls = 0
        val tunnel = ManagedUrnetworkTunnel(device) { cleanupCalls++ }
        val packet = byteArrayOf(1, 2, 3)

        assertEquals("ozero-urnet", tunnel.name)
        assertArrayEquals(packet, tunnel.readPacket())
        tunnel.writePacket(packet)
        tunnel.close()

        assertArrayEquals(packet, device.writtenPacket)
        assertEquals(1, device.closeCalls)
        assertEquals(1, cleanupCalls)
    }

    @Test
    fun `managed tunnel runs owned cleanup even when the device close fails`() {
        val closeFailure = IllegalStateException("device close failed")
        val device = RecordingTunnel(closeFailure = closeFailure)
        var cleanupCalls = 0
        val tunnel = ManagedUrnetworkTunnel(device) { cleanupCalls++ }

        assertSame(closeFailure, assertThrows(IllegalStateException::class.java) { tunnel.close() })
        assertEquals(1, cleanupCalls)
    }

    @Test
    fun `managed tunnel closes the device before surfacing owned cleanup failure`() {
        val cleanupFailure = IllegalStateException("owned directory cleanup failed")
        val device = RecordingTunnel()
        val tunnel = ManagedUrnetworkTunnel(device) { throw cleanupFailure }

        assertSame(cleanupFailure, assertThrows(IllegalStateException::class.java) { tunnel.close() })
        assertEquals(1, device.closeCalls)
    }

    @Test
    fun `managed tunnel retries directory cleanup without closing the device twice`() {
        val device = RecordingTunnel()
        var cleanupCalls = 0
        val tunnel = ManagedUrnetworkTunnel(device) {
            if (++cleanupCalls == 1) throw IOException("directory busy")
        }
        assertThrows(IOException::class.java) { tunnel.close() }
        tunnel.close()
        tunnel.close()
        assertEquals(1, device.closeCalls)
        assertEquals(2, cleanupCalls)
    }

    @Test
    fun `retryable startup cleanup attempts every resource and retries only failed resources`() {
        val events = mutableListOf<String>()
        var firstAttempts = 0
        var secondAttempts = 0
        var failFirst = true
        val first = AutoCloseable {
            events += "first"
            firstAttempts++
            if (failFirst) throw IllegalStateException("first close failed")
        }
        val second = AutoCloseable {
            events += "second"
            secondAttempts++
        }
        val cleanup = RetryableUrnetworkStartupCleanup(listOf(first, second))

        val firstFailure = assertThrows(IOException::class.java) { cleanup.close() }

        assertEquals("first close failed", firstFailure.cause?.message)
        assertEquals(listOf("first", "second"), events)
        assertEquals(1, firstAttempts)
        assertEquals(1, secondAttempts)

        failFirst = false
        cleanup.close()

        assertEquals(listOf("first", "second", "first"), events)
        assertEquals(2, firstAttempts)
        assertEquals(1, secondAttempts)
        cleanup.close()
        assertEquals(2, firstAttempts)
        assertEquals(1, secondAttempts)
    }

    @Test
    fun `retryable startup cleanup records all close failures while retaining each resource`() {
        val firstFailure = IllegalArgumentException("first resource")
        val secondFailure = IllegalStateException("second resource")
        var firstAttempts = 0
        var secondAttempts = 0
        val cleanup = RetryableUrnetworkStartupCleanup(
            listOf(
                AutoCloseable {
                    firstAttempts++
                    throw firstFailure
                },
                AutoCloseable {
                    secondAttempts++
                    throw secondFailure
                },
            ),
        )

        val failure = assertThrows(IOException::class.java) { cleanup.close() }

        assertSame(firstFailure, failure.cause)
        assertEquals(listOf(secondFailure), failure.cause?.suppressed?.toList())
        assertEquals(1, firstAttempts)
        assertEquals(1, secondAttempts)
        assertThrows(IOException::class.java) { cleanup.close() }
        assertEquals(2, firstAttempts)
        assertEquals(2, secondAttempts)
    }

    @Test
    fun `successful retryable cleanup is safely repeatable`() {
        var closeCalls = 0
        val cleanup = RetryableUrnetworkStartupCleanup(listOf(AutoCloseable { closeCalls++ }))

        cleanup.close()
        cleanup.close()

        assertEquals(1, closeCalls)
    }

    @Test
    fun `managed tunnel delegates close failure unchanged`() {
        val closeFailure = IOException("tunnel close failure")
        val tunnel = ManagedUrnetworkTunnel(RecordingTunnel(closeFailure = closeFailure))

        assertSame(closeFailure, assertThrows(IOException::class.java) { tunnel.close() })
        assertTrue(closeFailure.suppressed.isEmpty())
    }

    private class RecordingTunnel(
        private val closeFailure: Exception? = null,
    ) : PacketTunnelDevice {
        override val name = "ozero-urnet"
        private val packet = byteArrayOf(1, 2, 3)
        var writtenPacket: ByteArray? = null
            private set
        var closeCalls = 0
            private set

        override fun readPacket(): ByteArray? = packet

        override fun writePacket(packet: ByteArray) {
            writtenPacket = packet
        }

        override fun close() {
            closeCalls++
            closeFailure?.let { throw it }
        }
    }
}
