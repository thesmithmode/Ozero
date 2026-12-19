package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksControlRequestMatrixTest {
    @Test
    fun `control request parser maps unsupported commands and malformed addresses`() {
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { error("Malformed requests must not resolve hostnames") },
            destinationAllowed = { true },
        )
        val endpoint = server.start()
        val cases = listOf(
            RequestCase("wrong request version", byteArrayOf(4), null),
            RequestCase("absolute domain", domainRequest("relay.example."), 8),
            RequestCase("unsupported command", byteArrayOf(5, 2, 0, 1, 127, 0, 0, 1, 0, 80), 7),
            RequestCase("unsupported address type", byteArrayOf(5, 1, 0, 9), 8),
            RequestCase("empty domain", byteArrayOf(5, 1, 0, 3, 0), 8),
            RequestCase("oversized domain", oversizedDomainRequest(), 8),
            RequestCase("invalid IDN label", domainRequest("bad_name"), 8),
            RequestCase("zero CONNECT port", byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 0), 8),
            RequestCase("truncated IPv4 address", byteArrayOf(5, 1, 0, 1, 127), null),
            RequestCase("truncated IPv6 address", byteArrayOf(5, 1, 0, 4, 0, 0, 0), null),
        )

        try {
            cases.forEach { verifyRequestCase(endpoint, it) }
        } finally {
            server.close()
        }
        assertTrue(server.isClosed())
    }

    private fun verifyRequestCase(endpoint: WarpRoutedSocksEndpoint, case: RequestCase) {
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 2_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            authenticate(input, output, endpoint)
            output.write(case.request)
            output.flush()
            assertRequestReply(client, input, case)
        }
    }

    private fun assertRequestReply(client: Socket, input: DataInputStream, case: RequestCase) {
        val expectedStatus = case.expectedStatus
        if (expectedStatus == null) {
            client.shutdownOutput()
            assertEquals(-1, input.read(), case.label)
            return
        }

        val reply = ByteArray(10).also(input::readFully).map { it.toInt() and 0xff }
        assertEquals(
            listOf(5, expectedStatus, 0, 1, 0, 0, 0, 0, 0, 0),
            reply,
            case.label,
        )
    }

    private fun authenticate(input: DataInputStream, output: java.io.OutputStream, endpoint: WarpRoutedSocksEndpoint) {
        output.write(byteArrayOf(5, 1, 2))
        output.flush()
        assertEquals(5, input.readUnsignedByte())
        assertEquals(2, input.readUnsignedByte())
        val username = endpoint.username.toByteArray(Charsets.US_ASCII)
        val password = endpoint.password.toByteArray(Charsets.US_ASCII)
        output.write(
            byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(password.size.toByte()) + password,
        )
        output.flush()
        assertEquals(1, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        username.fill(0)
        password.fill(0)
    }

    private fun domainRequest(host: String): ByteArray {
        val domain = host.toByteArray(Charsets.US_ASCII)
        return byteArrayOf(5, 1, 0, 3, domain.size.toByte()) + domain + byteArrayOf(0, 80)
    }

    private fun oversizedDomainRequest(): ByteArray {
        val domain = ByteArray(254) { 'a'.code.toByte() }
        return byteArrayOf(5, 1, 0, 3, domain.size.toByte()) + domain + byteArrayOf(0, 80)
    }

    private data class RequestCase(
        val label: String,
        val request: ByteArray,
        val expectedStatus: Int?,
    )
}
