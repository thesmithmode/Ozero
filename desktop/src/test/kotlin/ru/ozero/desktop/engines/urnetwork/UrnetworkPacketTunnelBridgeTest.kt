package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkPacketTunnelBridgeTest {
    @Test
    fun `moves local tunnel traffic through the SDK packet batch contract`() {
        val tunnel = InMemoryPacketTunnel()
        val sdk = EchoPacketBatchPort()
        val bridge = UrnetworkPacketTunnelBridge(tunnel, sdk)
        try {
            bridge.start()
            val request = byteArrayOf(0x45, 0, 0, 20, 1, 2, 3, 4)
            val response = byteArrayOf(0x45, 0, 0, 20, 5, 6, 7, 8)

            tunnel.inject(request)
            assertArrayEquals(request, sdk.sentPackets.poll(2, TimeUnit.SECONDS))
            sdk.deliver(response)

            assertArrayEquals(response, tunnel.receivedPackets.poll(2, TimeUnit.SECONDS))
        } finally {
            bridge.close()
        }
        assertEquals(true, tunnel.closed)
        assertEquals(true, sdk.subscriptionClosed)
    }

    @Test
    fun `rejects truncated or empty packet frames`() {
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkPacketBatchCodec.encode(emptyList())
        }
        assertThrows(java.io.IOException::class.java) {
            UrnetworkPacketBatchCodec.decode(byteArrayOf(0, 4, 1, 2))
        }
    }

    @Test
    fun `cannot restart after close without leaking subscription or tunnel`() {
        val tunnel = InMemoryPacketTunnel()
        val sdk = EchoPacketBatchPort()
        val bridge = UrnetworkPacketTunnelBridge(tunnel, sdk)

        bridge.start()
        bridge.close()

        assertThrows(IllegalStateException::class.java) { bridge.start() }
        assertEquals(1, sdk.subscribeCount)
        assertEquals(1, tunnel.closeCount)
        assertFalse(bridge.isHealthy())
        assertTrue(sdk.subscriptionClosed)
    }

    @Test
    fun `codec round trips multiple packets and enforces packet boundaries`() {
        val packets = listOf(byteArrayOf(1), ByteArray(65_535) { it.toByte() }, byteArrayOf(3, 4))

        val decoded = UrnetworkPacketBatchCodec.decode(UrnetworkPacketBatchCodec.encode(packets))

        assertEquals(packets.size, decoded.size)
        packets.indices.forEach { assertArrayEquals(packets[it], decoded[it]) }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkPacketBatchCodec.encode(listOf(byteArrayOf()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkPacketBatchCodec.encode(listOf(ByteArray(65_536)))
        }
    }

    @Test
    fun `codec rejects invalid prefixes empty batch and oversized batch`() {
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkPacketBatchCodec.decode(byteArrayOf())
        }
        assertThrows(java.io.IOException::class.java) {
            UrnetworkPacketBatchCodec.decode(byteArrayOf(0))
        }
        assertThrows(java.io.IOException::class.java) {
            UrnetworkPacketBatchCodec.decode(byteArrayOf(0, 0))
        }
        assertThrows(java.io.IOException::class.java) {
            UrnetworkPacketBatchCodec.decode(byteArrayOf(0, 2, 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkPacketBatchCodec.decode(ByteArray(4 * 1024 * 1024 + 1))
        }
    }

    @Test
    fun `bridge reports SDK send rejection through its failure signal`() {
        val tunnel = InMemoryPacketTunnel()
        val sdk = EchoPacketBatchPort(acceptedPackets = 0)
        val bridge = UrnetworkPacketTunnelBridge(tunnel, sdk)
        try {
            val failure = bridge.start().also { tunnel.inject(byteArrayOf(1)) }
                .get(2, TimeUnit.SECONDS)

            assertEquals("URnetwork SDK did not accept the tunnel packet", failure.message)
            assertFalse(bridge.isHealthy())
        } finally {
            bridge.close()
        }
    }

    private class InMemoryPacketTunnel : PacketTunnelDevice {
        override val name: String = "test"
        val sentPackets = LinkedBlockingQueue<ByteArray>()
        val receivedPackets = LinkedBlockingQueue<ByteArray>()

        @Volatile var closed = false
        var closeCount = 0

        override fun readPacket(): ByteArray? = sentPackets.poll()
        override fun writePacket(packet: ByteArray) {
            receivedPackets.offer(packet)
        }
        override fun close() {
            closed = true
            closeCount += 1
        }

        fun inject(packet: ByteArray) {
            sentPackets.offer(packet)
        }
    }

    private class EchoPacketBatchPort(
        private val acceptedPackets: Int? = null,
    ) : UrnetworkPacketBatchPort {
        @Volatile private var listener: ((ByteArray) -> Unit)? = null

        @Volatile var subscriptionClosed = false
        var subscribeCount = 0
        val sentPackets = LinkedBlockingQueue<ByteArray>()

        override fun send(batch: ByteArray): Int {
            val packets = UrnetworkPacketBatchCodec.decode(batch)
            packets.forEach(sentPackets::offer)
            return acceptedPackets ?: packets.size
        }

        override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable {
            subscribeCount += 1
            listener = onBatch
            return AutoCloseable {
                subscriptionClosed = true
                listener = null
            }
        }

        fun deliver(packet: ByteArray) {
            listener?.invoke(UrnetworkPacketBatchCodec.encode(listOf(packet)))
        }
    }
}
