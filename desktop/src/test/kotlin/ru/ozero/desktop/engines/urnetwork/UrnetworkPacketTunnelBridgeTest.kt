package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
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

    private class InMemoryPacketTunnel : PacketTunnelDevice {
        override val name: String = "test"
        val sentPackets = LinkedBlockingQueue<ByteArray>()
        val receivedPackets = LinkedBlockingQueue<ByteArray>()

        @Volatile var closed = false

        override fun readPacket(): ByteArray? = sentPackets.poll()
        override fun writePacket(packet: ByteArray) {
            receivedPackets.offer(packet)
        }
        override fun close() {
            closed = true
        }

        fun inject(packet: ByteArray) {
            sentPackets.offer(packet)
        }
    }

    private class EchoPacketBatchPort : UrnetworkPacketBatchPort {
        @Volatile private var listener: ((ByteArray) -> Unit)? = null

        @Volatile var subscriptionClosed = false
        val sentPackets = LinkedBlockingQueue<ByteArray>()

        override fun send(batch: ByteArray): Int {
            UrnetworkPacketBatchCodec.decode(batch).forEach(sentPackets::offer)
            return UrnetworkPacketBatchCodec.decode(batch).size
        }

        override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable {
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
