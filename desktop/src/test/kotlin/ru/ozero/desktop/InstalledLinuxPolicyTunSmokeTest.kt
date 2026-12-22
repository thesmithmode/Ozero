package ru.ozero.desktop

import java.io.EOFException
import java.net.SocketTimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledLinuxPolicyTunSmokeTest {
    @Test
    fun `only the isolated lab veth and loopback are accepted`() {
        val lab = "1: lo: <LOOPBACK,UP>\n2: lab0@if5: <BROADCAST,UP>\n"
        InstalledLinuxPolicyTunSmoke.validateLinks(lab)
        for (invalid in listOf("", "1: lo:", lab + "3: eth0: <UP>", lab + "invalid", lab + "4: lab0: <UP>")) {
            assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.validateLinks(invalid) }
        }
    }

    @Test
    fun `DNS reply must match the question transaction result and policy fake IP range`() {
        val answer = InstalledDnsProbe.response.drop(2).toByteArray().apply {
            this[2] = 0x85.toByte()
            this[lastIndex - 3] = 198.toByte()
            this[lastIndex - 2] = 18
            this[lastIndex - 1] = 0
            this[lastIndex] = 2
        }
        assertEquals("198.18.0.2", InstalledLinuxPolicyTunSmoke.parseFakeIp(answer))
        val upper = answer.copyOf().apply { this[lastIndex - 2] = 19 }
        assertEquals("198.19.0.2", InstalledLinuxPolicyTunSmoke.parseFakeIp(upper))
        for ((first, second) in listOf(197 to 18, 198 to 17, 198 to 20)) {
            val outsideRange = answer.copyOf().apply {
                this[lastIndex - 3] = first.toByte()
                this[lastIndex - 2] = second.toByte()
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.parseFakeIp(outsideRange)
            }
            assertEquals("DNS bypassed policy FakeIP", failure.message)
        }
        for (index in listOf(0, 1, 3, 5, 7, 14, 26, 28, 31, 33, 39, 40)) {
            val changed = answer.copyOf().apply { this[index] = (this[index].toInt() xor 1).toByte() }
            assertThrows(IllegalStateException::class.java) { InstalledLinuxPolicyTunSmoke.parseFakeIp(changed) }
        }
        for (size in answer.indices) {
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.parseFakeIp(answer.copyOf(size))
            }
        }
    }

    @Test
    fun `successful or malformed HTTP after shutdown cannot satisfy the unavailable peer check`() {
        InstalledLinuxPolicyTunSmoke.requireUnavailable { throw EOFException() }
        InstalledLinuxPolicyTunSmoke.requireUnavailable { throw SocketTimeoutException() }
        for (body in listOf("policy-ipv4", "other", "")) {
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxPolicyTunSmoke.requireUnavailable { body }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstalledLinuxPolicyTunSmoke.requireUnavailable { throw IllegalArgumentException("Invalid target") }
        }
    }
}
