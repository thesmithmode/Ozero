package ru.ozero.enginesingbox

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class SingboxHttp204RoutedProbeTest {
    @Test
    fun `cancellation socket ownership has a stable JVM method identity across platforms`() {
        val names = RoutedProbeCancellation::class.java.declaredMethods.map { it.name }
        assertTrue("withSocket" in names)
        assertTrue(names.none { it.startsWith("withSocket$") })
    }

    @Test
    fun `TLS setup failures preserve the most specific cause without leaking endpoint or exception text`() {
        val cases = listOf(
            IOException("private", UnknownHostException("private")) to RoutedProbeResult.Reason.DNS,
            SSLHandshakeException("private").apply { initCause(CertificateException()) } to
                RoutedProbeResult.Reason.TLS_CERTIFICATE,
            SocketTimeoutException() to RoutedProbeResult.Reason.TIMEOUT,
            EOFException() to RoutedProbeResult.Reason.REMOTE_CLOSED,
            IOException("EOF") to RoutedProbeResult.Reason.REMOTE_CLOSED,
            SocketException("reset") to RoutedProbeResult.Reason.REMOTE_CLOSED,
            SocketException("closed") to RoutedProbeResult.Reason.REMOTE_CLOSED,
            IOException("broken pipe") to RoutedProbeResult.Reason.REMOTE_CLOSED,
            SocketException("SOCKS reply") to RoutedProbeResult.Reason.SOCKS_REPLY,
            SocketException("proxy connect") to RoutedProbeResult.Reason.SOCKS_REPLY,
            SocketException("proxy unavailable") to RoutedProbeResult.Reason.IO,
            SocketException() to RoutedProbeResult.Reason.IO,
            ConnectException("private") to RoutedProbeResult.Reason.CONNECT,
            SSLHandshakeException("private") to RoutedProbeResult.Reason.TLS_HANDSHAKE,
            SSLException("private") to RoutedProbeResult.Reason.TLS,
            IOException("private") to RoutedProbeResult.Reason.IO,
            IllegalStateException("private") to RoutedProbeResult.Reason.IO,
        )
        SocksHttpServer(204, "No Content", acceptPlainHttps = true).use { server ->
            for ((error, expected) in cases) {
                val probe = SingboxHttp204RoutedProbe(
                    diagnostic = server::recordProbeDiagnostic,
                    probeUrl = URL("https://gstatic.example/generate_204"),
                    fallbackProbeUrls = emptyList(),
                    sslSocketFactory = TestSslSocketFactory(AtomicBoolean(), error),
                )
                val result = assertIs<RoutedProbeResult.Failure>(
                    probe.probeUntil(server.port, System.nanoTime() + 3_000_000_000L),
                )
                assertEquals(expected, result.reason, error.toString())
                val detail = result.safeDetail.orEmpty()
                assertTrue("sampleEndpoint=gstatic" in detail)
                assertFalse("private" in detail || "gstatic.example" in detail)
            }
        }
    }

    @Test
    fun `hostname rejection precedes the request and a valid retry uses the explicit HTTPS port`() {
        SocksHttpServer(204, "No Content", acceptPlainHttps = true).use { server ->
            var trusted = false
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = server::recordProbeDiagnostic,
                probeUrl = URL("https://cloudflare.example:8443/generate_204"),
                fallbackProbeUrls = emptyList(),
                sslSocketFactory = TestSslSocketFactory(AtomicBoolean()),
                hostnameVerifier = { host, _ -> trusted && host == "cloudflare.example" },
            )
            val failure = assertIs<RoutedProbeResult.Failure>(
                probe.probeUntil(server.port, System.nanoTime() + 3_000_000_000L),
            )
            assertEquals(RoutedProbeResult.Reason.TLS_CERTIFICATE, failure.reason)
            assertTrue("sampleEndpoint=cloudflare" in failure.safeDetail.orEmpty())
            assertTrue(server.requestText.isEmpty())
            trusted = true
            assertTrue(probe.probeLatencyMsUntil(server.port, System.nanoTime() + 3_000_000_000L) > 0)
            assertTrue("Host: cloudflare.example:8443" in server.requestText)
            assertEquals(listOf(8443, 8443), server.destinationPorts)
        }
    }

    @Test
    fun `deadline reached immediately after SOCKS readiness records no attempted endpoint`() {
        var clock = 0L
        SocksHttpServer(204, "No Content").use { server ->
            val probe = SingboxHttp204RoutedProbe(nanoTime = { clock.also { clock += 2_000_000_000L } })
            val result = probe.probeUntil(server.port, 1_000_000_000L)
            assertEquals(RoutedProbeResult.Failure(RoutedProbeResult.Reason.TIMEOUT), result)
            assertTrue(server.destinationPorts.isEmpty())
        }
    }

    @Test
    fun `dominant failure wins over last endpoint failure`() {
        val result = representativeProbeFailure(
            listOf(
                RoutedProbeFailureSample(
                    RoutedProbeResult.Reason.REMOTE_CLOSED,
                    "remote-closed",
                    "EOFException",
                    "gstatic",
                ),
                RoutedProbeFailureSample(
                    RoutedProbeResult.Reason.REMOTE_CLOSED,
                    "remote-closed",
                    "SocketException",
                    "cloudflare",
                ),
                RoutedProbeFailureSample(
                    RoutedProbeResult.Reason.UNEXPECTED_RESPONSE,
                    "unexpected-response",
                    "none",
                    "msft",
                ),
            ),
        )

        assertEquals(RoutedProbeResult.Reason.REMOTE_CLOSED, result.reason)
        assertEquals(
            "endpoints=3 dominant=remote-closed counts=remote-closed:2,unexpected-response:1 " +
                "sampleRoot=EOFException sampleEndpoint=gstatic",
            result.safeDetail,
        )
    }

    @Test
    fun `diagnostic priority breaks equal failure counts`() {
        val result = representativeProbeFailure(
            listOf(
                RoutedProbeFailureSample(
                    RoutedProbeResult.Reason.TIMEOUT,
                    "timeout",
                    "SocketTimeoutException",
                    "gstatic",
                ),
                RoutedProbeFailureSample(
                    RoutedProbeResult.Reason.TLS_CERTIFICATE,
                    "tls-certificate",
                    "CertificateException",
                    "cloudflare",
                ),
            ),
        )

        assertEquals(RoutedProbeResult.Reason.TLS_CERTIFICATE, result.reason)
    }

    @Test
    fun `routed probe rejects non positive socks ports without opening connection`() = runTest {
        val probe = SingboxHttp204RoutedProbe(
            probeUrl = URL("http://127.0.0.1/generate_204"),
            timeoutMs = 100,
        )

        assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, probe.probeLatencyMs(0))
        assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, probe.probeLatencyMs(-1))
    }

    @Test
    fun `routed probe default configuration rejects invalid port`() = runTest {
        val probe = SingboxHttp204RoutedProbe()

        assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, probe.probeLatencyMs(0))
    }

    @Test
    fun `default routed probe includes every fallback endpoint`() {
        val urls = (
            listOf(SingboxHttp204RoutedProbe.PROBE_URL) +
                SingboxHttp204RoutedProbe.FALLBACK_PROBE_URLS
            )
            .distinct()

        assertTrue(urls.any { it.startsWith("https://") })
        assertTrue(urls.any { it.contains("gstatic") })
        assertTrue(urls.any { it.contains("msftconnecttest") })
        assertTrue(urls.any { it.contains("cloudflare") })
        assertEquals(3, urls.size)
    }

    @Test
    fun `HTTPS handshake failure falls back to HTTP 204 through SOCKS`() = runTest {
        SocksHttpServer(statusCode = 204, reason = "No Content").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("https://first.example/generate_204"),
                fallbackProbeUrls = listOf(URL("http://second.example/generate_204")),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertTrue(latency >= 1L)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `successful HTTPS branch performs SOCKS TLS verification and GET without fallback`() = runTest {
        val handshakeCalled = AtomicBoolean(false)
        val hostnameVerified = AtomicBoolean(false)
        SocksHttpServer(statusCode = 204, reason = "No Content", acceptPlainHttps = true).use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("https://secure.example/generate_204"),
                fallbackProbeUrls = listOf(URL("http://fallback.example/generate_204")),
                timeoutMs = 1_000,
                sslSocketFactory = TestSslSocketFactory(handshakeCalled),
                hostnameVerifier = { host, _ ->
                    hostnameVerified.set(host == "secure.example")
                    true
                },
            )

            val result = probe.probe(socks.port)

            assertTrue(result is RoutedProbeResult.Success)
            assertTrue(handshakeCalled.get())
            assertTrue(hostnameVerified.get())
            assertEquals(listOf(443), socks.destinationPorts)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe fails when HTTPS and HTTP endpoints all fail`() = runTest {
        SocksHttpServer(statusCode = 204, reason = "No Content", failuresBeforeResponse = 3).use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("https://first.example/generate_204"),
                fallbackProbeUrls = listOf(
                    URL("http://second.example/generate_204"),
                    URL("http://third.example/generate_204"),
                ),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertEquals("", socks.requestText)
        }
    }

    @Test
    fun `routed probe never falls back to direct HTTP`() = runTest {
        DirectHttpServer().use { direct ->
            SocksHttpServer(statusCode = 204, reason = "No Content", failuresBeforeResponse = 1).use { socks ->
                val probe = SingboxHttp204RoutedProbe(
                    diagnostic = socks::recordProbeDiagnostic,
                    probeUrl = URL("http://127.0.0.1:${direct.port}/generate_204"),
                    fallbackProbeUrls = emptyList(),
                    timeoutMs = 1_000,
                )

                val latency = probe.probeLatencyMs(socks.port)

                assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
                assertFalse(direct.accepted)
            }
        }
    }

    @Test
    fun `routed probe caps configured fallback endpoints`() = runTest {
        SocksHttpServer(statusCode = 204, reason = "No Content", failuresBeforeResponse = 2).use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://first.example/generate_204"),
                fallbackProbeUrls = listOf(
                    URL("http://second.example/generate_204"),
                    URL("http://third.example/generate_204"),
                ),
                timeoutMs = 100,
                maxProbeUrls = 1,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertEquals("", socks.requestText)
        }
    }

    @Test
    fun `routed probe tries later fallback when earlier endpoints fail`() = runTest {
        SocksHttpServer(statusCode = 204, reason = "No Content", failuresBeforeResponse = 2).use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://first.example/generate_204"),
                fallbackProbeUrls = listOf(
                    URL("http://second.example/generate_204"),
                    URL("http://third.example/generate_204"),
                ),
                timeoutMs = 100,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertTrue(latency >= 1L)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe with zero max urls returns failed without opening connection`() = runTest {
        SocksHttpServer(statusCode = 204, reason = "No Content").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
                maxProbeUrls = 0,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertEquals("", socks.requestText)
        }
    }

    @Test
    fun `routed probe succeeds after HTTP 204 through SOCKS`() = runTest {
        val ticks = 1_000L
        SocksHttpServer(statusCode = 204, reason = "No Content").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
                nanoTime = { ticks },
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(1L, latency)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe keeps measured latency above minimum`() = runTest {
        var ticks = 1_000L
        SocksHttpServer(statusCode = 204, reason = "No Content").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
                nanoTime = {
                    val current = ticks
                    ticks += 3_000_000L
                    current
                },
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(3L, latency)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe rejects HTTP 200 for generate 204 endpoint`() = runTest {
        SocksHttpServer(statusCode = 200, reason = "OK").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe accepts reachable Microsoft endpoint through SOCKS`() = runTest {
        SocksHttpServer(statusCode = 200, reason = "OK", body = "Microsoft Connect Test").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://www.msftconnecttest.com/connecttest.txt"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertTrue(latency >= 1L)
            assertTrue(socks.requestText.startsWith("GET /connecttest.txt "))
        }
    }

    @Test
    fun `routed probe rejects Microsoft endpoint with rewritten body`() = runTest {
        SocksHttpServer(statusCode = 200, reason = "OK", body = "unexpected").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://www.msftconnecttest.com/connecttest.txt"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertTrue(socks.requestText.startsWith("GET /connecttest.txt "))
        }
    }

    @Test
    fun `routed probe rejects HTTP redirect through SOCKS`() = runTest {
        SocksHttpServer(statusCode = 302, reason = "Found").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe rejects HTTP 500 response through SOCKS`() = runTest {
        SocksHttpServer(statusCode = 500, reason = "Server Error").use { socks ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = socks::recordProbeDiagnostic,
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 1_000,
            )

            val latency = probe.probeLatencyMs(socks.port)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
            assertTrue(socks.requestText.startsWith("GET /generate_204 "))
        }
    }

    @Test
    fun `routed probe rejects TCP listener without SOCKS HTTP 204`() = runTest {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(start = true, isDaemon = true) {
                runCatching { server.accept().use { } }
            }
            val probe = SingboxHttp204RoutedProbe(
                probeUrl = URL("http://127.0.0.1/generate_204"),
                fallbackProbeUrls = emptyList(),
                timeoutMs = 300,
            )

            val latency = probe.probeLatencyMs(server.localPort)

            assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
        }
    }

    @Test
    fun `routed probe returns failed when socks port is closed`() = runTest {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val probe = SingboxHttp204RoutedProbe(
            probeUrl = URL("http://127.0.0.1/generate_204"),
            fallbackProbeUrls = emptyList(),
            timeoutMs = 100,
        )

        val latency = probe.probeLatencyMs(closedPort)

        assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
    }

    @Test
    fun `routed probe maps non http connection failures to failed latency`() = runTest {
        val probe = SingboxHttp204RoutedProbe(
            probeUrl = URL("file:probe-resource"),
            fallbackProbeUrls = emptyList(),
            timeoutMs = 100,
        )

        val latency = probe.probeLatencyMs(1)

        assertEquals(SingboxHttp204RoutedProbe.LATENCY_FAILED, latency)
    }

    @Test
    fun `HTTPS rejects malformed replies and a success body served with an error status`() {
        for (status in listOf(200, 503)) {
            SocksHttpServer(
                status,
                "Unavailable",
                body = "Microsoft Connect Test",
                acceptPlainHttps = true,
                version = if (status == 200) "HTTP/2" else "HTTP/1.1",
            ).use { server ->
                val probe = SingboxHttp204RoutedProbe(
                    diagnostic = server::recordProbeDiagnostic,
                    probeUrl = URL("https://www.msftconnecttest.com/connecttest.txt"),
                    fallbackProbeUrls = emptyList(),
                    sslSocketFactory = TestSslSocketFactory(AtomicBoolean()),
                    hostnameVerifier = { _, _ -> true },
                )
                val result = probe.probeUntil(server.port, System.nanoTime() + 3_000_000_000L)
                val failure = assertIs<RoutedProbeResult.Failure>(result)
                assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, failure.reason)
                assertTrue("GET /connecttest.txt HTTP/1.1" in server.requestText)
            }
        }
    }

    @Test
    fun `unsupported scheme cannot send an HTTP request even with an accepted path`() {
        SocksHttpServer(204, "No Content").use { server ->
            val probe = SingboxHttp204RoutedProbe(
                diagnostic = server::recordProbeDiagnostic,
                probeUrl = URL("ftp://probe.example/generate_204"),
                fallbackProbeUrls = emptyList(),
            )
            val result = probe.probeUntil(server.port, System.nanoTime() + 3_000_000_000L)
            val failure = assertIs<RoutedProbeResult.Failure>(result)
            assertEquals(RoutedProbeResult.Reason.UNEXPECTED_RESPONSE, failure.reason)
            assertTrue(server.destinationPorts.isEmpty())
        }
    }

    private class SocksHttpServer(
        private val statusCode: Int,
        private val reason: String,
        failuresBeforeResponse: Int = 0,
        private val body: String = "",
        private val acceptPlainHttps: Boolean = false,
        private val version: String = "HTTP/1.1",
    ) : AutoCloseable {
        // The probe performs a readiness connection immediately before SOCKS.
        // Use its exact IPv4 listener and leave space for both connections on Windows.
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val failuresRemaining = AtomicInteger(failuresBeforeResponse)

        @Volatile private var stage = "accept"

        @Volatile private var fixtureFailure: String? = null

        @Volatile private var probeDiagnostic: String? = null
        private val worker = thread(start = true, isDaemon = true) {
            while (!server.isClosed) {
                stage = "accept"
                runCatching {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        handle(socket)
                    }
                }.onFailure { failure ->
                    if (!server.isClosed) fixtureFailure = "$stage:${failure.javaClass.simpleName}"
                }
            }
        }

        @Volatile
        var requestText: String = ""

        val destinationPorts = mutableListOf<Int>()

        val port: Int = server.localPort

        fun recordProbeDiagnostic(message: String, warning: Boolean) {
            probeDiagnostic = if (warning) "warning: $message" else message
        }

        private fun handle(socket: Socket) {
            stage = "greeting"
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val socksVersion = input.read()
            // The readiness socket closes without sending a greeting.
            if (socksVersion < 0) return
            assertEquals(5, socksVersion)
            val methods = input.readUnsignedByte()
            repeat(methods) { input.readUnsignedByte() }
            output.write(byteArrayOf(5, 0))
            output.flush()

            stage = "connect"
            assertEquals(5, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            input.readUnsignedByte()
            when (input.readUnsignedByte()) {
                1 -> input.skipNBytesCompat(4)
                3 -> input.skipNBytesCompat(input.readUnsignedByte().toLong())
                4 -> input.skipNBytesCompat(16)
                else -> error("unsupported address type")
            }
            val destinationPort = input.readUnsignedShort()
            synchronized(destinationPorts) { destinationPorts += destinationPort }
            output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
            output.flush()
            if (destinationPort == HTTPS_PORT && !acceptPlainHttps) return
            if (failuresRemaining.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) return

            stage = "request"
            val request = input.readHttpHeaders()
            // For a failed TLS setup the probe closes the already accepted SOCKS
            // connection; no HTTP response should be sent to that socket.
            if (request.isEmpty()) return
            requestText = request
            stage = "response"
            val responseBody = body.toByteArray(StandardCharsets.US_ASCII)
            output.write(
                "$version $statusCode $reason\r\nContent-Length: ${responseBody.size}\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
            output.write(responseBody)
            output.flush()
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { worker.join(1_000) }
            if (fixtureFailure != null || probeDiagnostic != null) {
                System.err.println("Synthetic SOCKS fixture: stage=$stage error=$fixtureFailure probe=$probeDiagnostic")
            }
        }

        private companion object {
            private const val HTTPS_PORT = 443
        }
    }

    private class TestSslSocketFactory(
        private val handshakeCalled: AtomicBoolean,
        private val failure: Throwable? = null,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = emptyArray()
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            failure?.let { throw it }
            return TestSslSocket(socket, handshakeCalled)
        }

        override fun createSocket(host: String, port: Int): Socket = error("unused")
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            error("unused")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("unused")
        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = error("unused")
    }

    private class TestSslSocket(
        private val delegate: Socket,
        private val handshakeCalled: AtomicBoolean,
    ) : SSLSocket() {
        override fun startHandshake() = handshakeCalled.set(true)
        override fun getSession(): SSLSession = javax.net.ssl.SSLContext.getDefault().createSSLEngine().session
        override fun getInputStream() = delegate.getInputStream()
        override fun getOutputStream() = delegate.getOutputStream()
        override fun close() = delegate.close()
        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<out String>) = Unit
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<out String>) = Unit
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) = Unit
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = true
    }

    private class DirectHttpServer : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val acceptedRef = AtomicBoolean(false)
        private val worker = thread(start = true, isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    acceptedRef.set(true)
                    socket.getOutputStream().write(
                        "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII),
                    )
                }
            }
        }

        val port: Int = server.localPort
        val accepted: Boolean
            get() = acceptedRef.get()

        override fun close() {
            runCatching { server.close() }
            runCatching { worker.join(1_000) }
        }
    }
}

private fun DataInputStream.skipNBytesCompat(count: Long) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            readUnsignedByte()
            remaining--
        }
    }
}

private fun DataInputStream.readHttpHeaders(): String {
    val bytes = ByteArrayOutputStream()
    var matched = 0
    while (matched < 4) {
        val next = read()
        if (next < 0) break
        bytes.write(next)
        matched = when {
            matched == 0 && next == '\r'.code -> 1
            matched == 1 && next == '\n'.code -> 2
            matched == 2 && next == '\r'.code -> 3
            matched == 3 && next == '\n'.code -> 4
            next == '\r'.code -> 1
            else -> 0
        }
    }
    return bytes.toString(StandardCharsets.US_ASCII.name())
}
