package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkPacketBridgeCleanupBoundaryTest {
    @Test
    fun `failed startup leaves a caller-owned tunnel for the caller to close`() {
        var tunnelCloses = 0
        val tunnel = object : PacketTunnelDevice {
            override val name = "test"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                tunnelCloses++
            }
        }
        val port = object : UrnetworkPacketBatchPort {
            override fun send(batch: ByteArray): Int = error("Unexpected send")
            override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable = throw IOException("subscribe")
        }
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port, ownsTunnel = false)
        assertThrows(IOException::class.java) { bridge.start() }
        bridge.close()
        assertEquals(0, tunnelCloses)
        tunnel.close()
        assertEquals(1, tunnelCloses)
    }

    @Test
    fun `successful startup transfers tunnel ownership exactly once`() {
        var tunnelCloses = 0
        val tunnel = object : PacketTunnelDevice {
            override val name = "test"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                tunnelCloses++
            }
        }
        val port = object : UrnetworkPacketBatchPort {
            override fun send(batch: ByteArray): Int = error("Unexpected send")
            override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable = AutoCloseable { }
        }
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port, ownsTunnel = false)
        bridge.start()
        bridge.takeTunnelOwnership()
        bridge.close()
        bridge.close()
        assertEquals(1, tunnelCloses)
    }

    @Test
    fun `failed subscription retains tunnel when startup cleanup fails`() {
        val subscribeError = IOException("subscribe failed")
        var tunnelCloses = 0
        val tunnel = object : PacketTunnelDevice {
            override val name = "test"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                if (++tunnelCloses == 1) throw IOException("tunnel busy")
            }
        }
        val port = object : UrnetworkPacketBatchPort {
            override fun send(batch: ByteArray): Int = error("Unexpected send")
            override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable = throw subscribeError
        }
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        val failure = assertThrows(IOException::class.java) { bridge.start() }
        assertSame(subscribeError, failure)
        assertEquals(1, failure.suppressed.size)
        assertFalse(bridge.isHealthy())
        bridge.close()
        bridge.close()
        assertEquals(2, tunnelCloses)
    }

    @Test
    fun `failed tunnel close retries only the remaining resource`() {
        var tunnelCloses = 0
        var subscriptionCloses = 0
        val closeError = IOException("tunnel busy")
        val tunnel = object : PacketTunnelDevice {
            override val name = "test"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                if (++tunnelCloses == 1) throw closeError
            }
        }
        val port = object : UrnetworkPacketBatchPort {
            override fun send(batch: ByteArray) = 1
            override fun subscribe(onBatch: (ByteArray) -> Unit) = AutoCloseable { subscriptionCloses++ }
        }
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        bridge.start()
        val failure = assertThrows(IllegalStateException::class.java) { bridge.close() }
        assertSame(closeError, failure.cause)
        assertFalse(bridge.isHealthy())
        assertThrows(IllegalStateException::class.java) { bridge.start() }
        bridge.close()
        bridge.close()
        assertEquals(2, tunnelCloses)
        assertEquals(1, subscriptionCloses)
    }

    @Test
    fun `read failure reaches the session signal and still closes both resources`() {
        val error = IOException("read failed")
        var tunnelCloses = 0
        var subscriptionCloses = 0
        val tunnel = object : PacketTunnelDevice {
            override val name = "test"
            override fun readPacket(): ByteArray? = throw error
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                tunnelCloses++
            }
        }
        val port = object : UrnetworkPacketBatchPort {
            override fun send(batch: ByteArray): Int = error("Unexpected send")
            override fun subscribe(onBatch: (ByteArray) -> Unit) = AutoCloseable { subscriptionCloses++ }
        }
        UrnetworkPacketTunnelBridge(tunnel, port).use { bridge ->
            assertSame(error, bridge.start().get(3, TimeUnit.SECONDS))
            assertFalse(bridge.isHealthy())
        }
        assertEquals(1, tunnelCloses)
        assertEquals(1, subscriptionCloses)
    }

    @Test
    fun `failed unsubscribe retains tunnel until the next close`() {
        val error = IOException("unsubscribe failed")
        var tunnelCloses = 0
        var subscriptionCloses = 0
        val tunnel = object : PacketTunnelDevice {
            override val name = "test"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                tunnelCloses++
            }
        }
        val port = object : UrnetworkPacketBatchPort {
            override fun send(batch: ByteArray) = 1
            override fun subscribe(onBatch: (ByteArray) -> Unit) = AutoCloseable {
                if (++subscriptionCloses == 1) throw error
            }
        }
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        bridge.start()
        val failure = assertThrows(IllegalStateException::class.java) { bridge.close() }
        assertSame(error, failure.cause)
        assertEquals(0, tunnelCloses)
        bridge.close()
        assertEquals(2, subscriptionCloses)
        assertEquals(1, tunnelCloses)
    }
}
