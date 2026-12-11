package ru.ozero.enginetgwss

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

class WarpSocksResponseCoverageTest {
    @Test
    fun `IPv6 and domain response addresses are preserved for TCP`() {
        val ipv6 = byteArrayOf(5, 0, 0, 4) + ByteArray(16) { (it + 1).toByte() } + byteArrayOf(0x1f, 0x90.toByte())
        assertArrayEquals(ipv6, WarpSocksRelay.readResponse(input(ipv6), command = 1))

        val name = "warp.local".encodeToByteArray()
        val domain = byteArrayOf(5, 5, 0, 3, name.size.toByte()) + name + byteArrayOf(0, 53)
        assertArrayEquals(domain, WarpSocksRelay.readResponse(input(domain), command = 1))
    }

    @Test
    fun `malformed and empty upstream addresses fail closed`() {
        val malformed = listOf(
            byteArrayOf(5, 0, 1, 1, 127, 0, 0, 1, 0, 53),
            byteArrayOf(5, 0, 0, 7),
            byteArrayOf(5, 0, 0, 3, 0),
        )
        malformed.forEach { response ->
            assertThrows(IOException::class.java) {
                WarpSocksRelay.readResponse(input(response), command = 1)
            }
        }
    }

    @Test
    fun `successful UDP response requires a local IPv4 relay`() {
        val remote = byteArrayOf(5, 0, 0, 4) + ByteArray(16) + byteArrayOf(0x1f, 0x90.toByte())
        assertThrows(IOException::class.java) { WarpSocksRelay.readResponse(input(remote), command = 3) }

        val localWildcard = byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0x1f, 0x90.toByte())
        val normalized = WarpSocksRelay.readResponse(input(localWildcard), command = 3)
        assertArrayEquals(byteArrayOf(127, 0, 0, 1), normalized.copyOfRange(4, 8))
    }

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))
}
