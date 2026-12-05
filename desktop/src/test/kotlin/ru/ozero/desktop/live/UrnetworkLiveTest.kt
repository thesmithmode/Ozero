package ru.ozero.desktop.live

import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopSdkSession
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

/**
 * Live URnetwork check: wallet bootstrap, best-available connect and a DNS round trip through the SDK packet path.
 * The packet device is in memory, so no host routes change. Runs only with OZERO_LIVE_ENGINE_TESTS=1.
 */
@EnabledIfEnvironmentVariable(named = "OZERO_LIVE_ENGINE_TESTS", matches = "1")
class UrnetworkLiveTest {
    @TempDir
    lateinit var storage: Path

    private class MemoryTunnel : PacketTunnelDevice {
        val outbound = LinkedBlockingQueue<ByteArray>()
        val inbound = LinkedBlockingQueue<ByteArray>()
        override val name = "memory-urnetwork"
        override fun readPacket(): ByteArray? = outbound.poll(50, TimeUnit.MILLISECONDS)
        override fun writePacket(packet: ByteArray) {
            inbound.put(packet)
        }
        override fun close() = Unit
    }

    @Test
    @Timeout(180)
    fun `urnetwork connects and carries a DNS round trip`() {
        val tunnel = MemoryTunnel()
        UrnetworkDesktopSdkSession.start(tunnel, AutoCloseable {}, storage, "ozero-live-test", termsAccepted = true)
            .use { session ->
                assertTrue(session.isReady(), "URnetwork session must be ready after start")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                var answered = false
                while (!answered && System.nanoTime() < deadline) {
                    tunnel.outbound.put(dnsQuery(QUERY_ID))
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    while (!answered && System.nanoTime() < until) {
                        val reply = tunnel.inbound.poll(200, TimeUnit.MILLISECONDS) ?: continue
                        answered = isDnsReply(reply, QUERY_ID)
                    }
                }
                println("URNETWORK DNS reply via SDK: $answered")
                assertTrue(answered, "URnetwork must return a DNS reply from 1.1.1.1")
            }
    }

    private fun dnsQuery(id: Int): ByteArray {
        val question = ByteBuffer.allocate(64).apply {
            putShort(id.toShort())
            putShort(0x0100)
            putShort(1)
            putShort(0)
            putShort(0)
            putShort(0)
            for (label in listOf("cloudflare", "com")) {
                put(label.length.toByte())
                put(label.toByteArray())
            }
            put(0)
            putShort(1)
            putShort(1)
        }
        val dns = question.array().copyOf(question.position())
        val udpLength = 8 + dns.size
        val total = 20 + udpLength
        val packet = ByteBuffer.allocate(total).apply {
            put(0x45)
            put(0)
            putShort(total.toShort())
            putShort(0x1234)
            putShort(0x4000)
            put(64)
            put(17)
            putShort(0)
            put(byteArrayOf(10, 88, 0, 2))
            put(byteArrayOf(1, 1, 1, 1))
            putShort(40_000.toShort())
            putShort(53)
            putShort(udpLength.toShort())
            putShort(0)
            put(dns)
        }.array()
        var sum = 0
        for (i in 0 until 20 step 2) sum += ((packet[i].toInt() and 0xff) shl 8) or (packet[i + 1].toInt() and 0xff)
        while (sum shr 16 != 0) sum = (sum and 0xffff) + (sum shr 16)
        val checksum = sum.inv() and 0xffff
        packet[10] = (checksum shr 8).toByte()
        packet[11] = checksum.toByte()
        return packet
    }

    private fun isDnsReply(packet: ByteArray, id: Int): Boolean {
        if (packet.size < 30 || (packet[0].toInt() shr 4) != 4 || packet[9].toInt() != 17) return false
        val ihl = (packet[0].toInt() and 0x0f) * 4
        val source = packet.copyOfRange(12, 16).map { it.toInt() and 0xff }
        val sourcePort = ((packet[ihl].toInt() and 0xff) shl 8) or (packet[ihl + 1].toInt() and 0xff)
        val replyId = ((packet[ihl + 8].toInt() and 0xff) shl 8) or (packet[ihl + 9].toInt() and 0xff)
        return source == listOf(1, 1, 1, 1) && sourcePort == 53 && replyId == id
    }

    private companion object {
        const val QUERY_ID = 0x4f7a
    }
}
