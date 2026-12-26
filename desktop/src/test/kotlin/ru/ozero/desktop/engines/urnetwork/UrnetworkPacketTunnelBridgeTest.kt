package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.LastErrorException
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkPacketTunnelBridgeTest {
    @Test
    fun `interrupted close waits for sender and restores interrupt after cleanup`() {
        val entered = CountDownLatch(1)
        val senderInterrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tunnel = InMemoryPacketTunnel()
        val port = EchoPacketBatchPort()
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        bridge.start {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                senderInterrupted.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            false
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val close = CompletableFuture.supplyAsync {
                Thread.currentThread().interrupt()
                try {
                    bridge.close()
                    Thread.currentThread().isInterrupted
                } finally {
                    Thread.interrupted()
                }
            }
            assertTrue(senderInterrupted.await(3, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(close.get(3, TimeUnit.SECONDS))
            assertTrue(port.subscriptionClosed)
            assertEquals(1, tunnel.closeCount)
        } finally {
            release.countDown()
            bridge.close()
        }
    }

    @Test
    fun `sender failure during a rejected receive preserves the original packet error`() {
        val firstFailure = ru.ozero.desktop.vpn.windows.WintunException("missing error code")
        val port = EchoPacketBatchPort()
        val sent = CountDownLatch(1)
        var writes = 0
        val tunnel = object : PacketTunnelDevice by InMemoryPacketTunnel() {
            override fun readPacket(): ByteArray {
                port.deliver(byteArrayOf(1))
                sent.countDown()
                throw IOException("secondary sender failure")
            }

            override fun writePacket(packet: ByteArray) {
                writes++
                throw firstFailure
            }
        }
        UrnetworkPacketTunnelBridge(tunnel, port).use { bridge ->
            val failure = bridge.start()
            assertTrue(sent.await(3, TimeUnit.SECONDS))
            assertSame(firstFailure, failure.get(3, TimeUnit.SECONDS))
            assertFalse(bridge.isHealthy())
        }
        assertEquals(1, writes)
    }

    @Test
    fun `bridge remains unready until subscription completes and a sender is available`() {
        lateinit var bridge: UrnetworkPacketTunnelBridge
        val port = object : UrnetworkPacketBatchPort by EchoPacketBatchPort() {
            override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable {
                assertFalse(bridge.isHealthy())
                return AutoCloseable {}
            }
        }
        val tunnel = InMemoryPacketTunnel()
        bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        bridge.use {
            it.start()
            assertTrue(it.isHealthy())
        }
        assertFalse(bridge.isHealthy())
        assertEquals(1, tunnel.closeCount)
    }

    @Test
    fun `interruption while joining a blocked sender allows a later clean stop`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tunnel = InMemoryPacketTunnel()
        val bridge = UrnetworkPacketTunnelBridge(tunnel, EchoPacketBatchPort())
        bridge.start {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                release.await(5, TimeUnit.SECONDS)
            }
            false
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            Thread.currentThread().interrupt()
            val failure = assertThrows(IllegalStateException::class.java) { bridge.close() }
            assertEquals("URnetwork packet sender did not stop", failure.cause?.message)
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(tunnel.closed)
        } finally {
            Thread.interrupted()
            release.countDown()
            bridge.close()
        }
        assertEquals(1, tunnel.closeCount)
    }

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

    @Test
    fun `transient backpressure retries only the blocked packet and preserves batch order`() {
        val port = EchoPacketBatchPort()
        val tunnel = InMemoryPacketTunnel()
        val attempts = mutableListOf<Int>()
        val device = object : PacketTunnelDevice by tunnel {
            override fun writePacket(packet: ByteArray) {
                attempts += packet.single().toInt()
                when (attempts.size) {
                    2 -> throw java.io.IOException("TUN", RuntimeException(com.sun.jna.LastErrorException(11)))
                    3 -> throw ru.ozero.desktop.vpn.windows.WintunException("ring full", 111)
                }
                tunnel.writePacket(packet)
            }
        }
        UrnetworkPacketTunnelBridge(device, port).use {
            val failure = it.start()
            port.deliver(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
            assertEquals(listOf(1, 2, 2, 2, 3), attempts)
            assertEquals(listOf(1, 2, 3), tunnel.receivedPackets.map { bytes -> bytes.single().toInt() })
            assertFalse(failure.isDone)
        }
    }

    @Test
    fun `persistent congestion is bounded and permanent write failures are never retried`() {
        for (code in listOf(111, 5)) {
            val port = EchoPacketBatchPort()
            val error = ru.ozero.desktop.vpn.windows.WintunException("write failed", code)
            var attempts = 0
            val device = object : PacketTunnelDevice by InMemoryPacketTunnel() {
                override fun writePacket(packet: ByteArray) {
                    attempts++
                    throw error
                }
            }
            UrnetworkPacketTunnelBridge(device, port).use {
                val failure = it.start()
                port.deliver(byteArrayOf(1), byteArrayOf(2))
                assertEquals(error, failure.get(1, TimeUnit.SECONDS))
                assertTrue(if (code == 111) attempts in 2..10 else attempts == 1)
                val before = attempts
                port.deliver(byteArrayOf(3))
                assertEquals(before, attempts)
            }
        }
    }

    @Test
    fun `retry budget is shared across packets in a batch`() {
        val port = EchoPacketBatchPort()
        val tunnel = InMemoryPacketTunnel()
        val overflow = ru.ozero.desktop.vpn.windows.WintunException("ring full", 111)
        val attempts = mutableListOf<Int>()
        val device = object : PacketTunnelDevice by tunnel {
            override fun writePacket(packet: ByteArray) {
                val value = packet.single().toInt()
                attempts += value
                if (value == 1 && attempts.size == 5) {
                    tunnel.writePacket(packet)
                    return
                }
                throw overflow
            }
        }
        UrnetworkPacketTunnelBridge(device, port).use {
            val failure = it.start()
            port.deliver(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
            assertSame(overflow, failure.get(2, TimeUnit.SECONDS))
            assertEquals(List(5) { 1 } + List(5) { 2 }, attempts)
            assertEquals(listOf(1), tunnel.receivedPackets.map { packet -> packet.single().toInt() })
        }
    }

    @Test
    fun `batch encoding counts framing bytes at the four MiB boundary`() {
        val packets = List(64) { ByteArray(65534) }
        val batch = UrnetworkPacketBatchCodec.encode(packets)
        assertEquals(4 * 1024 * 1024, batch.size)
        assertEquals(64, UrnetworkPacketBatchCodec.decode(batch).size)
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkPacketBatchCodec.encode(packets.dropLast(1) + ByteArray(65535))
        }
    }

    @Test
    fun `poll interval is bounded and duplicate starts never replace a subscription`() {
        val tunnel = InMemoryPacketTunnel()
        val sdk = EchoPacketBatchPort()
        for (invalid in listOf(0L, 101L)) {
            assertThrows(IllegalArgumentException::class.java) {
                UrnetworkPacketTunnelBridge(tunnel, sdk, invalid)
            }
        }
        UrnetworkPacketTunnelBridge(tunnel, sdk, 100).use {
            it.start()
            assertThrows(IllegalStateException::class.java) { it.start() }
            assertEquals(1, sdk.subscribeCount)
            assertTrue(it.isHealthy())
        }
        assertEquals(1, tunnel.closeCount)
    }

    @Test
    fun `failed subscription keeps the startup failure and suppresses tunnel cleanup failure`() {
        val failure = IllegalArgumentException("subscription")
        val cleanup = IOException("close tunnel")
        val tunnel = object : PacketTunnelDevice by InMemoryPacketTunnel() {
            override fun close() = throw cleanup
        }
        val port = object : UrnetworkPacketBatchPort by EchoPacketBatchPort() {
            override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable = throw failure
        }

        val bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        assertSame(failure, assertThrows(IllegalArgumentException::class.java) { bridge.start() })
        assertSame(cleanup, failure.suppressed.single())
        assertFalse(bridge.isHealthy())
        assertThrows(IllegalStateException::class.java) { bridge.start() }
    }

    @Test
    fun `only the nested Linux EAGAIN code permits a retry`() {
        val failures = listOf(
            IllegalArgumentException("write"),
            IOException("write"),
            IOException("write", RuntimeException()),
            IOException("write", RuntimeException(IllegalStateException())),
            IOException("write", RuntimeException(LastErrorException(5))),
            IOException("write", LastErrorException(11)),
        )
        for (error in failures) {
            val port = EchoPacketBatchPort()
            var attempts = 0
            val tunnel = object : PacketTunnelDevice by InMemoryPacketTunnel() {
                override fun writePacket(packet: ByteArray) {
                    attempts++
                    throw error
                }
            }
            UrnetworkPacketTunnelBridge(tunnel, port).use {
                val failure = it.start()
                port.deliver(byteArrayOf(1), byteArrayOf(2))
                assertSame(error, failure.get(2, TimeUnit.SECONDS))
                assertEquals(1, attempts)
                assertFalse(it.isHealthy())
            }
        }
    }

    @Test
    fun `stopping during a retry discards the remainder of the receive batch`() {
        lateinit var bridge: UrnetworkPacketTunnelBridge
        val sdk = EchoPacketBatchPort()
        var attempts = 0
        val tunnel = object : PacketTunnelDevice by InMemoryPacketTunnel() {
            override fun writePacket(packet: ByteArray) {
                attempts++
                bridge.stopPumping()
                throw IOException("busy", RuntimeException(LastErrorException(11)))
            }
        }
        bridge = UrnetworkPacketTunnelBridge(tunnel, sdk)
        bridge.use {
            val failure = bridge.start()
            sdk.deliver(byteArrayOf(1), byteArrayOf(2))
            assertEquals(1, attempts)
            assertFalse(failure.isDone)
            assertFalse(bridge.isHealthy())
        }
    }

    @Test
    fun `stopping inside a tunnel read does not forward the last packet to the SDK`() {
        lateinit var bridge: UrnetworkPacketTunnelBridge
        val sdk = EchoPacketBatchPort()
        val read = CountDownLatch(1)
        val tunnel = object : PacketTunnelDevice by InMemoryPacketTunnel() {
            override fun readPacket(): ByteArray {
                bridge.stopPumping()
                read.countDown()
                return byteArrayOf(1)
            }
        }
        bridge = UrnetworkPacketTunnelBridge(tunnel, sdk)
        bridge.use {
            bridge.start()
            assertTrue(read.await(2, TimeUnit.SECONDS))
        }
        assertTrue(sdk.sentPackets.isEmpty())
    }

    @Test
    fun `unsolicited sender interruption signals failure`() {
        val error = InterruptedException("sender")
        UrnetworkPacketTunnelBridge(InMemoryPacketTunnel(), EchoPacketBatchPort()).use {
            val failure = it.start { throw error }
            assertSame(error, failure.get(2, TimeUnit.SECONDS))
            assertFalse(it.isHealthy())
        }
    }

    @Test
    fun `interrupted close retains the tunnel until the sender and subscription have stopped`() {
        val tunnel = InMemoryPacketTunnel()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val unsubscribe = IOException("subscription")
        var closes = 0
        val port = object : UrnetworkPacketBatchPort by EchoPacketBatchPort() {
            override fun subscribe(onBatch: (ByteArray) -> Unit) = AutoCloseable {
                if (++closes == 1) throw unsubscribe
            }
        }
        val bridge = UrnetworkPacketTunnelBridge(tunnel, port)
        bridge.start {
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                release.await(5, TimeUnit.SECONDS)
            }
            false
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            Thread.currentThread().interrupt()
            val failure = assertThrows(IllegalStateException::class.java) { bridge.close() }
            assertSame(unsubscribe, failure.cause)
            assertEquals("URnetwork packet sender did not stop", unsubscribe.suppressed.single().message)
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(0, tunnel.closeCount)
        } finally {
            Thread.interrupted()
            release.countDown()
            bridge.close()
        }
        assertEquals(1, tunnel.closeCount)
        assertEquals(2, closes)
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

        fun deliver(vararg packets: ByteArray) {
            listener?.invoke(UrnetworkPacketBatchCodec.encode(packets.toList()))
        }
    }
}
