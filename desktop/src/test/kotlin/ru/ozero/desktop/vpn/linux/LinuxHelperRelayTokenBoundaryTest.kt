package ru.ozero.desktop.vpn.linux

import java.util.Base64
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxHelperRelayTokenBoundaryTest {
    @Test
    fun `canonical token is decoded and encoded input is cleared`() {
        val token = ByteArray(LinuxHelperRelayToken.SIZE) { it.toByte() }
        val encoded = Base64.getUrlEncoder().withoutPadding().encode(token)

        assertArrayEquals(token, LinuxHelperRelayToken.decodeAndClear(encoded))
        assertTrue(encoded.all { it == 0.toByte() })
    }

    @Test
    fun `invalid and noncanonical tokens are rejected and cleared`() {
        val canonical = Base64.getUrlEncoder().withoutPadding().encode(ByteArray(LinuxHelperRelayToken.SIZE))
        val noncanonical = canonical.copyOf().apply { this[lastIndex] = 'B'.code.toByte() }
        val invalid = canonical.copyOf().apply { this[0] = '!'.code.toByte() }
        for (encoded in listOf(noncanonical, invalid, byteArrayOf(1, 2, 3))) {
            assertNull(LinuxHelperRelayToken.decodeAndClear(encoded))
            assertTrue(encoded.all { it == 0.toByte() })
        }
    }
}
