package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopDnsWireBoundaryTest {
    private val host = "a.example"

    private fun response(name: String = host, vararg records: ByteArray): ByteArray {
        val packet = DnsMessage.query(name, 1, 21)
        packet[2] = 0x81.toByte()
        packet[7] = records.size.toByte()
        return records.fold(packet) { bytes, record -> bytes + record }
    }

    private fun encoded(name: String) = DnsMessage.query(name, 1, 0).let { it.copyOfRange(12, it.size - 4) }

    private fun record(owner: String, type: Int, data: ByteArray, family: Int = 1): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.write(encoded(owner))
            it.writeShort(type)
            it.writeShort(family)
            it.writeInt(30)
            it.writeShort(data.size)
            it.write(data)
        }
        return bytes.toByteArray()
    }

    @Test
    fun `response reader and question writer agree at the 253 character limit`() {
        val name = List(3) { "a".repeat(63) }.plus("b".repeat(61)).joinToString(".")
        assertEquals(253, name.length)
        val address = record(name, 1, byteArrayOf(1, 2, 3, 4))
        assertEquals("1.2.3.4", DnsMessage.addresses(response(name, address), name, 1, 21).single().hostAddress)
        assertThrows(IllegalArgumentException::class.java) { DnsMessage.query(name + "b", 1, 21) }
    }

    @Test
    fun `only reachable internet class addresses are returned once`() {
        val target = "edge.example"
        val bytes = byteArrayOf(1, 2, 3, 4)
        val address = record(target, 1, bytes)
        val reply = response(
            host,
            record(host, 5, encoded(target)),
            record("other.example", 5, encoded(host)),
            record(host, 5, encoded("wrong.example"), 3),
            record(host, 1, byteArrayOf(4, 3, 2, 1), 3),
            record("wrong.example", 1, byteArrayOf(5, 6, 7, 8)),
            address,
            address,
        )
        assertEquals(listOf("1.2.3.4"), DnsMessage.addresses(reply, host, 1, 21).map { it.hostAddress })
    }

    @Test
    fun `compressed names reject truncated pointers excessive jumps and non text labels`() {
        val header = response().copyOf(12)
        val chain = (1..33).flatMap { listOf(192.toByte(), (12 + it * 2).toByte()) }.toByteArray()
        for (invalid in listOf(byteArrayOf(192.toByte()), chain + 0.toByte(), byteArrayOf(1, 127, 0))) {
            assertThrows(IllegalArgumentException::class.java) { DnsMessage.addresses(header + invalid, host, 1, 21) }
        }
    }

    @Test
    fun `cancellation runs each registered hook once despite unregister and callback errors`() {
        val cancellation = UpstreamDnsCancellation()
        val events = mutableListOf<String>()
        val removed: () -> Unit = { events += "removed" }
        cancellation.register(removed)
        cancellation.unregister(removed)
        cancellation.register { error("hook failed") }
        cancellation.register { events += "active" }
        cancellation.cancel()
        cancellation.cancel()
        cancellation.register { events += "late" }
        assertEquals(listOf("active", "late"), events)
    }
}
