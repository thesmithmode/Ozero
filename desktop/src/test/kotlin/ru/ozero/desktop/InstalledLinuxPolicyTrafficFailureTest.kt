package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.net.SocketTimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledLinuxPolicyTrafficFailureTest {
    @Test
    fun `policy DNS accepts a complete uncompressed answer matching the query`() {
        val question = InstalledDnsProbe.query.drop(2).toByteArray()
        val name = question.copyOfRange(12, question.size - 4)
        val reply = fakeIpReply()
        val uncompressed = reply.take(question.size).toByteArray() + name + reply.drop(question.size + 2)

        assertEquals("198.18.0.2", InstalledLinuxPolicyTunSmoke.parseFakeIp(uncompressed))
        uncompressed[question.size + 1] = 'x'.code.toByte()
        assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.parseFakeIp(uncompressed) }
    }

    @Test
    fun `policy DNS rejects non-query opcodes incomplete additional records and trailing data`() {
        val invalid = listOf(
            fakeIpReply().apply { this[2] = 0x89.toByte() },
            fakeIpReply().apply { this[11] = 1 },
            fakeIpReply() + byteArrayOf(0),
        )
        invalid.forEach { reply ->
            assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.parseFakeIp(reply) }
        }
    }

    @Test
    fun `partial replies after shutdown cannot count as upstream loss`() {
        InstalledLinuxPolicyTunSmoke.requireUnavailable { readInstalledHttpMarker("".byteInputStream()) }
        for (reply in listOf("H", "HTTP/1.1 200 OK\r\n", "x".repeat(16_384))) {
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireUnavailable { readInstalledHttpMarker(reply.byteInputStream()) }
            }
        }
    }

    @Test
    fun `timeout after the first response byte cannot count as upstream loss`() {
        val input = object : ByteArrayInputStream(byteArrayOf(72)) {
            override fun read(): Int = if (available() == 0) throw SocketTimeoutException() else super.read()
        }
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireUnavailable { readInstalledHttpMarker(input) }
        }
    }

    private fun fakeIpReply() = InstalledDnsProbe.response.drop(2).toByteArray().apply {
        byteArrayOf(198.toByte(), 18, 0, 2).copyInto(this, size - 4)
    }
}
