package ru.ozero.desktop.engines.gfvpn

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials

class GfVpnTrafficProbeTest {
    @Test
    fun `trace needs a complete recognized public response`() {
        val format = GfVpnTrafficProbe.Format.TRACE
        val accepted = listOf(
            "ip=8.8.8.8\nts=1700000000.1\ncolo=AMS\n",
            "ip=2001:4860:4860::8888\nts=1700000000\ncolo=SJC\n",
        )
        val rejected = listOf(
            "", "ip=8.8.8.8\n", "ts=1\ncolo=AMS\n", "ip=10.0.0.1\nts=1\ncolo=AMS\n",
            "ip=8.8.8.8\nts=0\ncolo=AMS\n", "ip=8.8.8.8\nts=NaN\ncolo=AMS\n",
            "ip=8.8.8.8\nts=1\ncolo=\n", "ip=8.8.8.8\nts=1\ncolo=ams\n",
        )
        accepted.forEach { assertTrue(GfVpnTrafficProbe.validResponse(format, it), it) }
        rejected.forEach { assertFalse(GfVpnTrafficProbe.validResponse(format, it), it) }
    }

    @Test
    fun `DNS response requires successful complete matching global IPv4 answer`() {
        val format = GfVpnTrafficProbe.Format.DNS
        val answer = """{"name":"example.com.","type":1,"data":"8.8.8.8"}"""
        val header = """"Status":0,"TC":false,"Question":[{"name":"example.com.","type":1}]"""
        val valid = """{$header,"Answer":[$answer]}"""
        val accepted = listOf(
            valid,
            """{$header,"Answer":[null,{"name":"EXAMPLE.COM.","type":1,"data":"8.8.4.4"}]}""",
        )
        val rejected = listOf(
            "", "{}", "{", """{$header,"Answer":[]}""",
            valid.replace("\"Status\":0", "\"Status\":3"),
            valid.replace("\"Status\":0", "\"Status\":\"0\""),
            valid.replace("\"TC\":false", "\"TC\":true"),
            valid.replace("\"TC\":false,", ""),
            valid.replace("\"Question\":[{\"name\":\"example.com.\",\"type\":1}]", "\"Question\":[]"),
            "$valid trailing",
            """{$header,"Answer":[{"name":"other.example.","type":1,"data":"8.8.8.8"}]}""",
            """{$header,"Answer":[{"name":"example.com.","type":28,"data":"8.8.8.8"}]}""",
            """{$header,"Answer":[{"name":"example.com.","type":1,"data":"2001:4860:4860::8888"}]}""",
            """{$header,"Answer":[{"name":"example.com.","type":1,"data":"10.0.0.1"}]}""",
            """{$header,"Answer":[{"name":"example.com.","type":1,"data":"example.com"}]}""",
            """{$header,"Answer":[{"name":"example.com.","type":1,"data":"256.1.1.1"}]}""",
        )
        accepted.forEach { assertTrue(GfVpnTrafficProbe.validResponse(format, it), it) }
        rejected.forEach { assertFalse(GfVpnTrafficProbe.validResponse(format, it), it) }
    }

    @Test
    fun `invalid proxy parameters and unsafe targets fail without a connection`() {
        val credentials = SocksCredentials("user", "password")
        val targets = listOf(
            "not a url",
            "http://1.1.1.1/trace",
            "https://example.com/trace",
            "https://256.1.1.1/trace",
        ).map { GfVpnTrafficProbe.Endpoint(it, GfVpnTrafficProbe.Format.TRACE) }
        assertFalse(GfVpnTrafficProbe.verify(0, credentials, targets))
        assertFalse(GfVpnTrafficProbe.verify(12345, SocksCredentials("bad user", "password"), targets))
        assertFalse(GfVpnTrafficProbe.verify(12345, credentials, targets))
        assertFalse(GfVpnTrafficProbe.verify(12345, credentials, emptyList()))
    }

    @Test
    fun `DNS rejects malformed questions and numeric answers without resolving hosts`() {
        val format = GfVpnTrafficProbe.Format.DNS
        val question = """{"name":"example.com.","type":1}"""
        fun response(questions: String, data: String) =
            """{"Status":0,"TC":false,"Question":[$questions],""" +
                """"Answer":[{"name":"example.com.","type":1,"data":"$data"}]}"""

        assertTrue(GfVpnTrafficProbe.validResponse(format, response(question, "8.8.4.4")))
        val invalid = listOf(
            response("$question,$question", "8.8.4.4"),
            response("null", "8.8.4.4"),
            response(question.replace("example.com.", "other.example."), "8.8.4.4"),
            response(question.replace("\"type\":1", "\"type\":28"), "8.8.4.4"),
        ) + listOf("8.8.8", "8.8.8.8.8", "8..8.8", "8.8.8.256", "8.8.8.0000", "8.8.8.a", "8.8.8.-1")
            .map { response(question, it) }
        invalid.forEach { assertFalse(GfVpnTrafficProbe.validResponse(format, it), it) }
    }

    @Test
    fun `requires authenticated SOCKS and verifies TLS and response`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace",
                    GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                val credentials = SocksCredentials("user", "password")
                assertFalse(
                    GfVpnTrafficProbe.verify(proxy.port, SocksCredentials("user", "wrong"), listOf(target), trust),
                )
                assertEquals(0, server.requestCount)
                server.enqueue(
                    MockResponse().setBody("ip=8.8.8.8\nts=1700000000\ncolo=AMS\n")
                        .addHeader("Connection", "close"),
                )
                assertTrue(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(target), trust))
                assertEquals(1, server.requestCount)
                val wrongName = target.copy(url = "https://127.0.0.2:${server.port}/trace")
                assertFalse(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(wrongName), trust))
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun `domain fallback sends SOCKS domain and validates TLS without local DNS`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://probe.example.test:${server.port}/trace", GfVpnTrafficProbe.Format.TRACE, remoteDns = true,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                server.enqueue(MockResponse().setBody("ip=8.8.8.8\nts=1700000000\ncolo=AMS\n"))
                assertTrue(
                    GfVpnTrafficProbe.verify(proxy.port, SocksCredentials("user", "password"), listOf(target), trust),
                )
                assertEquals(3, proxy.lastAddressType)
                assertEquals("probe.example.test", proxy.lastDestination)
                assertEquals(1, server.requestCount)
                assertEquals("close", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Connection"))
                assertTrue(proxy.clientClosed.await(2, TimeUnit.SECONDS), "Completed probe still owns the SOCKS socket")
                val wrongName = target.copy(url = "https://wrong.example.test:${server.port}/trace")
                val credentials = SocksCredentials("user", "password")
                assertFalse(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(wrongName), trust))
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun `chunked trace must reach EOF within the response limit`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace", GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                val credentials = SocksCredentials("user", "password")
                val trace = "ip=8.8.8.8\nts=1700000000\ncolo=AMS\npad=".padEnd(8_192, 'x')
                server.enqueue(MockResponse().setChunkedBody(trace + "x", 1_024))
                server.enqueue(MockResponse().setChunkedBody(trace, 1_024))
                assertFalse(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(target), trust))
                assertTrue(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(target), trust))
                assertEquals(2, server.requestCount)
                repeat(2) {
                    assertEquals("close", server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Connection"))
                }
            }
        }
    }

    @Test
    fun `rejects redirects private addresses and oversized responses and tries next target`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace",
                    GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                val credentials = SocksCredentials("user", "password")
                server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", target.url))
                server.enqueue(MockResponse().setBody("ip=10.0.0.1"))
                server.enqueue(MockResponse().setBody("ip=8.8.8.8\n" + "x".repeat(9000)))
                val dnsBody = """{"Status":0,"TC":false,"Question":[{"name":"example.com.","type":1}],""" +
                    """"Answer":[{"name":"example.com.","type":1,"data":"8.8.8.8"}]}"""
                server.enqueue(MockResponse().setBody(dnsBody))
                val dns = target.copy(format = GfVpnTrafficProbe.Format.DNS)
                assertTrue(
                    GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(target, target, target, dns), trust),
                )
                assertEquals(4, server.requestCount)
                val name = target.copy(url = "https://localhost:${server.port}/trace")
                assertFalse(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(name), trust))
                assertEquals(4, server.requestCount)
            }
        }
    }

    @Test
    fun `exited runtime stops fallback and cannot confirm a successful response`() {
        val tls = localTls
        for (firstResponse in listOf(
            MockResponse().setResponseCode(503),
            MockResponse().setBody("ip=8.8.8.8\nts=1700000000\ncolo=AMS\n"),
        )) {
            MockWebServer().use { server ->
                server.useHttps(tls.server.socketFactory, false)
                server.start(LOOPBACK, 0)
                LocalSocks(server.port).use { proxy ->
                    val target = GfVpnTrafficProbe.Endpoint(
                        "https://127.0.0.1:${server.port}/trace", GfVpnTrafficProbe.Format.TRACE,
                    )
                    val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                    val credentials = SocksCredentials("user", "password")
                    server.enqueue(firstResponse)
                    server.enqueue(MockResponse().setBody("ip=8.8.8.8\nts=1700000000\ncolo=AMS\n"))

                    assertFalse(
                        GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(target, target), trust) {
                            server.requestCount == 0
                        },
                    )
                    assertEquals(1, server.requestCount)
                    assertTrue(GfVpnTrafficProbe.verify(proxy.port, credentials, listOf(target), trust) { true })
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun `failed HTTP responses are skipped and a valid trace stops further probes`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace",
                    GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                server.enqueue(MockResponse().setResponseCode(503))
                server.enqueue(MockResponse().setResponseCode(204))
                server.enqueue(MockResponse().setBody("ip=127.0.0.1\n"))
                server.enqueue(MockResponse().setBody("ip=8.8.8.8\nts=1700000000\ncolo=AMS\n"))
                assertTrue(
                    GfVpnTrafficProbe.verify(
                        proxy.port,
                        SocksCredentials("user", "password"),
                        List(5) { target },
                        trust,
                    ),
                )
                assertEquals(4, server.requestCount)
            }
        }
    }

    @Test
    fun `interrupt cancels active HTTPS and never advances to another target`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace", GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val failure = AtomicReference<Throwable?>()
                val interrupted = AtomicBoolean(false)
                val worker = thread {
                    try {
                        GfVpnTrafficProbe.verify(
                            proxy.port, SocksCredentials("user", "password"), List(4) { target }, trust,
                        )
                    } catch (error: Throwable) {
                        failure.set(error)
                        interrupted.set(Thread.currentThread().isInterrupted)
                    }
                }
                try {
                    assertTrue(server.takeRequest(3, TimeUnit.SECONDS) != null)
                } finally {
                    worker.interrupt()
                    worker.join(2_000)
                }
                assertFalse(worker.isAlive)
                assertTrue(failure.get() is InterruptedException)
                assertTrue(interrupted.get())
                assertTrue(proxy.clientClosed.await(2, TimeUnit.SECONDS), "Cancelled HTTPS still owns the SOCKS socket")
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun `runtime exit interrupts a stalled HTTPS request without waiting for a timeout or fallback`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace", GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                val exited = CompletableFuture<Unit>()
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val result = CompletableFuture.supplyAsync {
                    GfVpnTrafficProbe.verify(
                        proxy.port, SocksCredentials("user", "password"), List(4) { target }, trust,
                        runtimeExit = exited,
                    )
                }
                try {
                    assertTrue(server.takeRequest(4, TimeUnit.SECONDS) != null)
                } finally {
                    exited.complete(Unit)
                }
                assertFalse(result.get(1, TimeUnit.SECONDS))
                assertTrue(proxy.clientClosed.await(2, TimeUnit.SECONDS))
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun `shared deadline prevents later HTTPS probes`() {
        val tls = localTls
        MockWebServer().use { server ->
            server.useHttps(tls.server.socketFactory, false)
            server.start(LOOPBACK, 0)
            LocalSocks(server.port).use { proxy ->
                val target = GfVpnTrafficProbe.Endpoint(
                    "https://127.0.0.1:${server.port}/trace", GfVpnTrafficProbe.Format.TRACE,
                )
                val trust = GfVpnTrafficProbe.TestTrust(tls.client.socketFactory, tls.manager)
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
                assertFalse(
                    GfVpnTrafficProbe.verify(
                        proxy.port, SocksCredentials("user", "password"), List(4) { target }, trust, deadline,
                    ),
                )
                assertTrue(server.requestCount <= 1)
            }
        }
    }

    private class LocalSocks(private val destinationPort: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 20, LOOPBACK)
        private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
        val port: Int get() = listener.localPort
        val clientClosed = CountDownLatch(1)

        @Volatile
        var lastAddressType: Int? = null

        @Volatile
        var lastDestination: String? = null

        init {
            thread(isDaemon = true) {
                try {
                    while (!listener.isClosed) {
                        val socket = listener.accept()
                        sockets.add(socket)
                        thread(isDaemon = true) { serve(socket) }
                    }
                } catch (_: java.io.IOException) {
                    // Listener closed.
                }
            }
        }

        private fun serve(socket: Socket) {
            try {
                socket.use {
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    check(input.readUnsignedByte() == 5)
                    val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
                    check(2.toByte() in methods)
                    output.write(byteArrayOf(5, 2))
                    check(input.readUnsignedByte() == 1)
                    val user = ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.US_ASCII)
                    val pass = ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.US_ASCII)
                    val accepted = user == "user" && pass == "password"
                    output.write(byteArrayOf(1, (if (accepted) 0 else 1).toByte()))
                    if (!accepted) return
                    check(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 1)
                    check(input.readUnsignedByte() == 0)
                    val addressType = input.readUnsignedByte()
                    val size = when (addressType) {
                        1 -> 4
                        3 -> input.readUnsignedByte()
                        4 -> 16
                        else -> return
                    }
                    val address = ByteArray(size).also(input::readFully)
                    lastAddressType = addressType
                    lastDestination = if (addressType == 3) address.toString(Charsets.US_ASCII) else null
                    input.readUnsignedShort()
                    Socket(LOOPBACK, destinationPort).use { upstream ->
                        sockets.add(upstream)
                        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
                        thread(isDaemon = true) {
                            try {
                                socket.getInputStream().copyTo(upstream.getOutputStream())
                            } catch (_: java.io.IOException) {
                                // Either peer may close first.
                            } finally {
                                // Forward EOF so a waiting server also observes client cancellation.
                                runCatching { upstream.shutdownOutput() }
                                clientClosed.countDown()
                            }
                        }
                        upstream.getInputStream().copyTo(output)
                        sockets.remove(upstream)
                    }
                }
            } catch (_: java.io.IOException) {
                // A failed TLS handshake or rejected client may close early.
            } finally {
                sockets.remove(socket)
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private data class LocalTls(val server: SSLContext, val client: SSLContext, val manager: X509TrustManager)

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val localTls: LocalTls by lazy { createTls() }

        fun createTls(): LocalTls {
            val directory = Files.createTempDirectory("oz-gfvpn-tls-")
            val store = directory.resolve("peer.p12")
            val password = "local-test-password"
            try {
                val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
                val process = ProcessBuilder(
                    keytool.toString(), "-genkeypair", "-alias", "peer", "-keyalg", "RSA", "-keysize", "2048",
                    "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password,
                    "-keypass", password, "-dname", "CN=Local test", "-ext", "SAN=ip:127.0.0.1,dns:probe.example.test",
                    "-validity", "2", "-noprompt",
                ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    error("Timed out creating TLS fixture")
                }
                check(process.exitValue() == 0) { "Could not create TLS fixture" }
                val keys = KeyStore.getInstance("PKCS12")
                Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
                val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                keyManagers.init(keys, password.toCharArray())
                val server = SSLContext.getInstance("TLS")
                server.init(keyManagers.keyManagers, null, null)
                val trusted = KeyStore.getInstance("PKCS12")
                trusted.load(null, null)
                trusted.setCertificateEntry("peer", keys.getCertificate("peer"))
                val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                managers.init(trusted)
                val manager = managers.trustManagers.filterIsInstance<X509TrustManager>().single()
                val client = SSLContext.getInstance("TLS")
                client.init(null, arrayOf(manager), null)
                return LocalTls(server, client, manager)
            } finally {
                Files.deleteIfExists(store)
                Files.deleteIfExists(directory)
            }
        }
    }
}
