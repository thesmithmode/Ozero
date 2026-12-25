package ru.ozero.enginesingbox

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxRoutedProbeHttpResponseMatrixTest {

    @Test
    fun `HTTP parser rejects unsupported and malformed status lines`() = runTest {
        listOf(
            "HTTP/2 204 No Content\r\n\r\n",
            "HTTP/1.1\r\n\r\n",
            "HTTP/1.1 nope No Content\r\n\r\n",
            "not-an-http-status\r\n\r\n",
        ).forEach { response ->
            SocksResponseServer(response).use { server ->
                val result = probe().probe(server.port)

                assertIs<RoutedProbeResult.Failure>(result)
                assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, result.reason)
            }
        }
    }

    @Test
    fun `HTTP parser rejects incomplete and overlong status lines`() = runTest {
        val overlong = "HTTP/1.1 204 " + "x".repeat(1_030) + "\r\n\r\n"
        listOf("", "HTTP/1.1 204 OK\r\nX-Test: unfinished", overlong).forEach { response ->
            SocksResponseServer(response).use { server ->
                val result = probe().probe(server.port)

                assertIs<RoutedProbeResult.Failure>(result)
                assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, result.reason)
            }
        }
    }

    @Test
    fun `HTTP parser rejects a response without a header terminator`() = runTest {
        val response = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            repeat(64) { append("X-Test-$it: value\r\n") }
        }
        SocksResponseServer(response).use { server ->
            val result = probe().probe(server.port)

            assertIs<RoutedProbeResult.Failure>(result)
            assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, result.reason)
        }
    }

    @Test
    fun `HTTP 1 point 0 empty 204 response is accepted`() = runTest {
        SocksResponseServer("HTTP/1.0 204 No Content\r\n\r\n").use { server ->
            val result = probe().probe(server.port)

            assertIs<RoutedProbeResult.Success>(result)
            assertTrue(result.latencyMs >= 1L)
        }
    }

    @Test
    fun `complete 204 response succeeds before the routed socket closes`() = runTest {
        SocksResponseServer(
            "HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n",
            keepOpen = true,
        ).use { server ->
            assertIs<RoutedProbeResult.Success>(probe().probe(server.port))
            assertEquals("GET /generate_204 HTTP/1.1", server.requestLine)
        }
    }

    @Test
    fun `Microsoft endpoint accepts expected prefix with a body beyond parser cap`() = runTest {
        val responseBody = "Microsoft Connect Test" + "x".repeat(400)
        val response = "HTTP/1.1 200 OK\r\nContent-Length: ${responseBody.length}\r\n\r\n$responseBody"
        SocksResponseServer(response).use { server ->
            val probe = SingboxHttp204RoutedProbe(
                probeUrl = URL("http://www.msftconnecttest.com/connecttest.txt"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
            )

            val result = probe.probe(server.port)

            assertIs<RoutedProbeResult.Success>(result)
        }
    }

    @Test
    fun `probe preserves query parameters and tolerates LF terminated headers`() = runTest {
        SocksResponseServer("HTTP/1.1 204 OK\nX-Check: true\n\n").use { server ->
            val probe = SingboxHttp204RoutedProbe(
                probeUrl = URL("http://probe.example/generate_204?client=test"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 2_000,
            )
            assertIs<RoutedProbeResult.Success>(probe.probe(server.port))
            assertEquals("GET /generate_204?client=test HTTP/1.1", server.requestLine)
        }
    }

    @Test
    fun `legacy latency probes distinguish a zero duration from failure`() = runTest {
        val zero = SingboxRoutedProbe { 0L }
        val failed = SingboxRoutedProbe { -1L }
        assertEquals(RoutedProbeResult.Success(0L), zero.probe(8080))
        assertEquals(RoutedProbeResult.Failure(RoutedProbeResult.Reason.IO), failed.probe(8080))
    }

    private fun probe() = SingboxHttp204RoutedProbe(
        probeUrl = URL("http://probe.example/generate_204"),
        fallbackProbeUrls = emptyList(),
        timeoutMs = 1_000,
    )

    private class SocksResponseServer(
        private val response: String,
        private val keepOpen: Boolean = false,
    ) : AutoCloseable {
        @Volatile
        var requestLine: String? = null
            private set

        private val listener = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        private val worker = thread(start = true, isDaemon = true) {
            runCatching {
                // The readiness check only verifies that the local SOCKS listener accepts TCP.
                listener.accept().use { }
                listener.accept().use { socket -> serve(socket) }
            }
        }

        val port: Int = listener.localPort

        private fun serve(socket: Socket) {
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            check(input.readUnsignedByte() == 5)
            val methodCount = input.readUnsignedByte()
            repeat(methodCount) { input.readUnsignedByte() }
            output.write(byteArrayOf(5, 0))
            output.flush()

            check(input.readUnsignedByte() == 5)
            check(input.readUnsignedByte() == 1)
            input.readUnsignedByte() // reserved
            when (input.readUnsignedByte()) {
                1 -> skipFully(input, 4)
                3 -> skipFully(input, input.readUnsignedByte())
                4 -> skipFully(input, 16)
                else -> error("unexpected SOCKS address type")
            }
            input.readUnsignedShort() // destination port
            output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
            output.flush()
            readHeaders(input)
            output.write(response.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            if (keepOpen) {
                socket.soTimeout = 5_000
                input.read()
            }
        }

        override fun close() {
            runCatching { listener.close() }
            runCatching { worker.join(1_000) }
        }

        private fun readHeaders(input: DataInputStream) {
            val line = StringBuilder()
            var matched = 0
            while (matched < 4) {
                val next = input.read()
                if (next < 0) return
                if (requestLine == null) {
                    if (next == '\r'.code) requestLine = line.toString() else line.append(next.toChar())
                }
                matched = when {
                    matched == 0 && next == '\r'.code -> 1
                    matched == 1 && next == '\n'.code -> 2
                    matched == 2 && next == '\r'.code -> 3
                    matched == 3 && next == '\n'.code -> 4
                    next == '\r'.code -> 1
                    else -> 0
                }
            }
        }

        private fun skipFully(input: DataInputStream, count: Int) {
            repeat(count) { input.readUnsignedByte() }
        }
    }
}
