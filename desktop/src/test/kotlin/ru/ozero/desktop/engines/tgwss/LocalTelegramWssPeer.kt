package ru.ozero.desktop.engines.tgwss

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString

/** A loopback TLS peer with a self-signed test certificate and normal hostname verification. */
internal class LocalTelegramWssPeer : AutoCloseable {
    private val tls = createTestTls()
    private val server = MockWebServer()
    val requests = LinkedBlockingQueue<RecordedRequest>()
    val messages = LinkedBlockingQueue<ByteArray>()
    val clientSocketFactory = tls.clientContext.socketFactory
    val trustManager = tls.trustManager
    val port: Int get() = server.port

    init {
        server.useHttps(tls.serverContext.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.offer(request)
                return MockResponse()
                    .withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            messages.offer(bytes.toByteArray())
                            webSocket.send(bytes)
                        }
                    })
                    .addHeader("Sec-WebSocket-Protocol", "binary")
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    override fun close() = server.shutdown()

    private data class TestTls(
        val serverContext: SSLContext,
        val clientContext: SSLContext,
        val trustManager: X509TrustManager,
    )

    private fun createTestTls(): TestTls {
        val directory = Files.createTempDirectory("oz-tgwss-tls-")
        val store = directory.resolve("peer.p12")
        val password = "local-test-password"
        try {
            generateKeyStore(store, password)
            val keys = KeyStore.getInstance("PKCS12")
            Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keyManagers.init(keys, password.toCharArray())
            val serverContext = SSLContext.getInstance("TLS")
            serverContext.init(keyManagers.keyManagers, null, null)

            val trusted = KeyStore.getInstance("PKCS12")
            trusted.load(null, null)
            trusted.setCertificateEntry("local-peer", keys.getCertificate("peer"))
            val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trustManagers.init(trusted)
            val manager = trustManagers.trustManagers.filterIsInstance<X509TrustManager>().single()
            val clientContext = SSLContext.getInstance("TLS")
            clientContext.init(null, arrayOf(manager), null)
            return TestTls(serverContext, clientContext, manager)
        } finally {
            Files.deleteIfExists(store)
            Files.deleteIfExists(directory)
        }
    }

    private fun generateKeyStore(store: Path, password: String) {
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
        val process = ProcessBuilder(
            keytool.toString(), "-genkeypair", "-alias", "peer", "-keyalg", "RSA", "-keysize", "2048",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password,
            "-keypass", password, "-dname", "CN=TGWSS local test",
            "-ext", "SAN=dns:*.web.telegram.org", "-validity", "2", "-noprompt",
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            error("Timed out creating the local TLS fixture")
        }
        check(process.exitValue() == 0) { "Could not create the local TLS fixture" }
    }
}
