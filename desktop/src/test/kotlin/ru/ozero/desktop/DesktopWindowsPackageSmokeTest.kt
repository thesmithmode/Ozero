package ru.ozero.desktop

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertIterableEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.concurrent.thread

class DesktopWindowsPackageSmokeTest {
    @Test
    fun `controlled upstream reports SOCKS and HTTP progress for installed smoke diagnostics`() {
        val stages = CopyOnWriteArrayList<String>()
        ControlledSocksUpstream("203.0.113.7", 18_080, "marker", cycles = 1, reportProgress = stages::add)
            .use { upstream ->
                fun socksRequest(
                    port: Int,
                    request: ByteArray,
                ): ByteArray = Socket("127.0.0.1", upstream.port).use { client ->
                    client.soTimeout = 2_000
                    val input = client.getInputStream()
                    val output = client.getOutputStream()
                    output.write(byteArrayOf(5, 1, 0))
                    assertEquals(0, input.readNBytes(2)[1].toInt())
                    output.write(
                        byteArrayOf(
                            5,
                            1,
                            0,
                            1,
                            203.toByte(),
                            0,
                            113,
                            7,
                            (port shr 8).toByte(),
                            port.toByte(),
                        ),
                    )
                    assertEquals(0, input.readNBytes(10)[1].toInt())
                    output.write(request)
                    input.readBytes()
                }
                Socket("127.0.0.1", upstream.port).use { idleClient ->
                    idleClient.soTimeout = 2_000
                    val input = idleClient.getInputStream()
                    idleClient.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertEquals(0, input.readNBytes(2)[1].toInt())
                    val httpResponse = socksRequest(
                        18_080,
                        "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\n\r\n".toByteArray(),
                    )
                    assertEquals("marker", httpResponse.decodeToString().substringAfter("\r\n\r\n"))
                    assertArrayEquals(
                        InstalledDnsProbe.response,
                        socksRequest(InstalledDnsProbe.PORT, InstalledDnsProbe.query),
                    )
                }
                upstream.awaitRequests()
            }

        assertEquals(3, stages.count { it == "client-accepted" })
        assertEquals(3, stages.count { it == "socks-no-auth-response-sent" })
        assertTrue(
            stages.containsAll(
                listOf(
                    "socks-command-connect",
                    "socks-connect-received",
                    "socks-connect-accepted",
                    "http-request-received",
                    "http-response-sent",
                    "dns-response-sent",
                ),
            ),
        )
    }

    @Test
    fun `HTTP smoke accepts a complete framed marker without waiting for socket closure`() {
        val response = "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nmarker".toByteArray()
        val input = object : InputStream() {
            private var offset = 0

            override fun read(): Int {
                if (offset >= response.size) throw SocketTimeoutException("The peer has not closed")
                return response[offset++].toInt() and 0xff
            }
        }

        assertEquals("marker", readInstalledHttpMarker(input))
    }

    @Test
    fun `HTTP smoke reports request and response stages separately`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 2_000
        val serverThread = thread(name = "desktop-http-smoke-stage-test") {
            server.use { listener ->
                listener.accept().use { client ->
                    client.soTimeout = 2_000
                    val request = client.getInputStream().bufferedReader().readLine()
                    assertEquals("GET /ozero-vpn-smoke HTTP/1.1", request)
                    client.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nmarker"
                            .toByteArray(),
                    )
                    client.getOutputStream().flush()
                }
            }
        }
        val stages = mutableListOf<String>()

        try {
            assertEquals(
                "marker",
                requestInstalledHttpMarker(
                    destination = "127.0.0.1",
                    port = server.localPort,
                    reportStage = stages::add,
                ),
            )
        } finally {
            serverThread.join(2_000)
            server.close()
        }

        assertIterableEquals(
            listOf(
                "http-request-sent",
                "http-response-headers-received",
                "http-response-status-verified",
                "http-response-body-received",
            ),
            stages,
        )
    }

    @Test
    fun `HTTP smoke rejects missing duplicate oversized and truncated response framing`() {
        val invalidResponses = listOf(
            "HTTP/1.1 200 OK\r\n\r\nmarker",
            "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nContent-Length: 6\r\n\r\nmarker",
            "HTTP/1.1 200 OK\r\nContent-Length: 16385\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nmark",
        )

        invalidResponses.forEach { response ->
            assertThrows(IllegalStateException::class.java) {
                readInstalledHttpMarker(response.byteInputStream())
            }
        }
    }

    @Test
    fun `package smoke refuses to run outside Windows before entering installed checks`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val reportedStages = mutableListOf<String>()

        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.run { stage -> reportedStages.add(stage) }
        }

        assertEquals("Windows package smoke is available only on Windows", failure.message)
        assertEquals(emptyList<String>(), reportedStages)
    }
}
