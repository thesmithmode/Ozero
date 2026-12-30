package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRuleSetNetworkFieldsTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `multiple interface and mixed family prefixes are validated before caching`() {
        val file = File(directory, "network.srs")
        val cache = RuleSetValidationCache()
        val ipv4 = byteArrayOf(4, 192.toByte(), 0, 2, 0, 24)
        val ipv6 = byteArrayOf(16, 0x20, 0x01, 0x0d, 0xb8.toByte()) + ByteArray(12) + byteArrayOf(64)
        val interfaceMap = byteArrayOf(21, 2, 0, 1) + ipv4 + byteArrayOf(1, 1) + ipv6
        val mixedPrefixes = byteArrayOf(22, 2) + ipv4 + ipv6
        val payload = byteArrayOf(1, 0) + interfaceMap + mixedPrefixes + byteArrayOf(255.toByte(), 0)
        file.writeBytes(testRuleSetBytes(4, payload))
        assertTrue(isValidRuleSet(file))
        assertTrue(cache.isValid(file))

        val invalidIpv6 = ipv6.copyOf().also { it[it.lastIndex] = 129.toByte() }
        val malformed = byteArrayOf(1, 0) + interfaceMap + byteArrayOf(22, 2) + ipv4 + invalidIpv6 +
            byteArrayOf(255.toByte(), 0)
        file.writeBytes(testRuleSetBytes(4, malformed))
        assertFalse(isValidRuleSet(file))
        assertFalse(cache.isValid(file))
        assertFalse(cache.isValid(file))

        file.writeBytes(testRuleSetBytes(4, payload))
        assertTrue(cache.isValid(file))
    }
}
