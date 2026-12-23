package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstalledLinuxVpnSmokeEndpointParserMatrixTest {
    @Test
    fun `HTTP marker parser accepts bounded response header variations`() {
        val cases = listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\nMARK" to "MARK",
            "HTTP/1.1 200 OK\r\ncontent-length: 4 \r\nX-Test: value\r\n\r\nPASS" to "PASS",
        )

        cases.forEach { (response, expected) ->
            assertEquals(expected, parse(response))
        }
    }

    @Test
    fun `HTTP marker parser rejects invalid status and every bad content length class`() {
        val responses = listOf(
            "HTTP/1.0 200 OK\r\nContent-Length: 1\r\n\r\nx",
            "HTTP/1.1 201 OK\r\nContent-Length: 1\r\n\r\nx",
            "HTTP/1.1 200 OK\r\n\r\nx",
            "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 1\r\n\r\nx",
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\nx",
            "HTTP/1.1 200 OK\r\nContent-Length: nope\r\n\r\nx",
            "HTTP/1.1 200 OK\r\nContent-Length: 2147483648\r\n\r\nx",
            "HTTP/1.1 200 OK\r\nContent-Length: 16385\r\n\r\n${"x".repeat(16_385)}",
        )

        responses.forEach { response ->
            assertThrows(IllegalStateException::class.java, { parse(response) }, response.take(80))
        }
    }

    @Test
    fun `HTTP marker parser requires complete bounded headers and exact response body`() {
        val incompleteHeaders = listOf(
            "",
            "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n",
        )
        incompleteHeaders.forEach { response ->
            assertThrows(IOException::class.java) { parse(response) }
        }

        assertThrows(IllegalStateException::class.java) {
            parse("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabc")
        }
        assertThrows(IllegalStateException::class.java) {
            parse("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabcEXTRA")
        }
        val fixedHeader = "HTTP/1.1 200 OK\r\nX-Pad: \r\nContent-Length: 1\r\n\r\na"
        val padding = "x".repeat(16_384 - fixedHeader.length)
        val exactLimitHeader = fixedHeader.replace("X-Pad: ", "X-Pad: $padding")
        assertEquals(16_384, exactLimitHeader.toByteArray(StandardCharsets.US_ASCII).size)
        assertEquals("a", parse(exactLimitHeader))
        assertThrows(IOException::class.java) {
            parse("HTTP/1.1 200 OK\r\nX-Pad: ${"x".repeat(16_384)}\r\n\r\n")
        }
    }

    @Test
    fun `DNS probe frames carry a matching query id and a complete response`() {
        val query = InstalledDnsProbe.query
        val response = InstalledDnsProbe.response
        val queryPayloadLength = ((query[0].toInt() and 0xff) shl 8) or (query[1].toInt() and 0xff)
        val responsePayloadLength = ((response[0].toInt() and 0xff) shl 8) or (response[1].toInt() and 0xff)

        assertEquals(query.size - 2, queryPayloadLength)
        assertEquals(response.size - 2, responsePayloadLength)
        assertTrue(query.size >= 14)
        assertEquals(query.copyOfRange(2, 4).toList(), response.copyOfRange(2, 4).toList())
        assertTrue((response[4].toInt() and 0x80) != 0)
        assertEquals(53, InstalledDnsProbe.PORT)
    }

    private fun parse(response: String): String = readInstalledHttpMarker(
        ByteArrayInputStream(response.toByteArray(StandardCharsets.US_ASCII)),
    )
}
