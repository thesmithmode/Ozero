package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WarpSocksRelayProtocolTest {
    @Test
    fun `reads IPv4 IPv6 and domain SOCKS replies`() {
        val ipv4 = byteArrayOf(5, 0, 0, 1, 1, 2, 3, 4, 0x13, 0x88.toByte())
        assertArrayEquals(ipv4, WarpSocksRelay.readResponse(input(ipv4), command = 1))

        val ipv6 = byteArrayOf(5, 2, 0, 4) + ByteArray(16) { (it + 1).toByte() } + byteArrayOf(0, 53)
        assertArrayEquals(ipv6, WarpSocksRelay.readResponse(input(ipv6), command = 1))

        val domainName = "proxy.example".encodeToByteArray()
        val domain = byteArrayOf(5, 4, 0, 3, domainName.size.toByte()) + domainName + byteArrayOf(1, 187.toByte())
        assertArrayEquals(domain, WarpSocksRelay.readResponse(input(domain), command = 1))
    }

    @Test
    fun `UDP association rewrites wildcard loopback and rejects non-local or invalid endpoints`() {
        val wildcard = byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0x13, 0x89.toByte())
        val rewritten = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0x13, 0x89.toByte())
        assertArrayEquals(rewritten, WarpSocksRelay.readResponse(input(wildcard), command = 3))

        val local = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 2, 0x13, 0x89.toByte())
        assertArrayEquals(local, WarpSocksRelay.readResponse(input(local), command = 3))

        val public = byteArrayOf(5, 0, 0, 1, 1, 1, 1, 1, 0x13, 0x89.toByte())
        assertThrows(IOException::class.java) { WarpSocksRelay.readResponse(input(public), command = 3) }

        val missingPort = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0)
        assertThrows(IOException::class.java) { WarpSocksRelay.readResponse(input(missingPort), command = 3) }

        val domain = byteArrayOf(5, 0, 0, 3, 1, 120, 0x13, 0x89.toByte())
        assertThrows(IOException::class.java) { WarpSocksRelay.readResponse(input(domain), command = 3) }

        val rejectedUdp = byteArrayOf(5, 1, 0, 3, 1, 120, 0, 0)
        assertArrayEquals(rejectedUdp, WarpSocksRelay.readResponse(input(rejectedUdp), command = 3))
    }

    @Test
    fun `rejects malformed or truncated upstream responses`() {
        listOf(
            byteArrayOf(4, 0, 0, 1, 127, 0, 0, 1, 0, 53),
            byteArrayOf(5, 0, 1, 1, 127, 0, 0, 1, 0, 53),
            byteArrayOf(5, 0, 0, 5),
            byteArrayOf(5, 0, 0, 3, 0),
        ).forEach { response ->
            assertThrows(IOException::class.java) { WarpSocksRelay.readResponse(input(response), command = 1) }
        }

        assertThrows(EOFException::class.java) {
            WarpSocksRelay.readResponse(input(byteArrayOf(5, 0, 0, 1, 127, 0)), command = 1)
        }
    }

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))
}
