package ru.ozero.desktop.engines.singbox

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.ModernTlsBean
import ru.ozero.singboxfmt.TuicBean

@EnabledOnOs(OS.LINUX)
@Tag("native")
class BundledSingboxModernSessionsTest {
    @TempDir lateinit var root: Path
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val password = "local-session-password"
    private val uuid = "00000000-0000-4000-8000-000000000001"

    @ParameterizedTest(name = "{0} carries traffic through the bundled local peer")
    @ValueSource(strings = ["hysteria2", "tuic", "anytls"])
    fun `modern generated profiles carry traffic through bundled local peers`(protocol: String) {
        requireBundledRuntime()
        val cert = createCertificate()
        val emptyCertDir = Files.createDirectory(root.resolve("empty-certs"))
        val bean = when (protocol) {
            "hysteria2" -> Hysteria2Bean()
            "tuic" -> TuicBean().apply { uuid = this@BundledSingboxModernSessionsTest.uuid }
            "anytls" -> AnyTlsBean()
            else -> error("Unsupported protocol: $protocol")
        }
        BundledSingboxRuntime.extract().use { runtime ->
            exercisePeer(runtime.executable, bean, cert, emptyCertDir)
        }
    }

    private fun exercisePeer(executable: Path, bean: ModernTlsBean, cert: Path, emptyCertDir: Path) {
        MockWebServer().use { target ->
            target.start(loopback, 0)
            ServerSocket(0, 1, loopback).use { trap ->
                startPeer(executable, bean, cert, emptyCertDir, trap.localPort, target)
            }
        }
    }

    private fun startPeer(
        executable: Path,
        bean: ModernTlsBean,
        cert: Path,
        emptyCertDir: Path,
        trapPort: Int,
        target: MockWebServer,
    ) {
        val peerPort = if (bean is AnyTlsBean) {
            availableSingboxTestPort(trapPort, target.port)
        } else {
            DatagramSocket(0, loopback).use { it.localPort }
        }
        bean.apply {
            serverAddress = "node.example"
            serverPort = peerPort
            password = this@BundledSingboxModernSessionsTest.password
            sni = "session.test"
        }
        DesktopSingboxProcess(executable).use { peer ->
            val state = peer.start(peerConfig(bean, cert, trapPort, target.port), root.resolve("peer"))
            assertTrue(state is DesktopSingboxProcess.State.ProcessRunning, state.toString())
            exerciseClient(executable, bean, cert, emptyCertDir, trapPort, target)
        }
    }

    private fun exerciseClient(
        executable: Path,
        bean: ModernTlsBean,
        cert: Path,
        emptyCertDir: Path,
        trapPort: Int,
        target: MockWebServer,
    ) {
        val socksPort = availableSingboxTestPort(bean.serverPort, trapPort, target.port)
        val config = JSONObject(
            ConfigBuilder.buildProfileChainProxyConfig(bean, emptyList(), socksPort, ipv6Enabled = false),
        )
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("node.example", outbound.getString("server"))
        outbound.put("server", loopback.hostAddress)
        SingboxDesktopProxyEngine(
            executable, root.resolve("client"), socksPort,
            processStarter = { builder ->
                builder.environment()["SSL_CERT_FILE"] = cert.toString()
                builder.environment()["SSL_CERT_DIR"] = emptyCertDir.toString()
                startParentBoundProcess(builder)
            },
        ).use { engine ->
            target.enqueue(MockResponse().setBody("routed-session").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
            engine.start(config.toString()).use {
                val response = request(socksPort, trapPort)
                assertTrue(
                    response.startsWith("HTTP/1.1 200") && response.endsWith("routed-session"),
                    bean.javaClass.simpleName,
                )
                assertEquals("/session", target.takeRequest(5, TimeUnit.SECONDS)?.path)
            }
        }
    }

    private fun request(socksPort: Int, destinationPort: Int): String =
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, socksPort))).use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(loopback, destinationPort), 10_000)
            val request = "GET /session HTTP/1.1\r\nHost: local\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            socket.getInputStream().bufferedReader().readText()
        }

    private fun createCertificate(): Path {
        val cert = root.resolve("cert.pem")
        val process = ProcessBuilder(
            "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
            "-keyout", root.resolve("key.pem").toString(), "-out", cert.toString(), "-days", "2",
            "-subj", "/CN=session.test", "-addext", "subjectAltName=DNS:session.test",
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Certificate generation timed out")
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        return cert
    }

    private fun peerConfig(bean: ModernTlsBean, cert: Path, trapPort: Int, targetPort: Int): String {
        val type = when (bean) {
            is Hysteria2Bean -> "hysteria2"
            is TuicBean -> "tuic"
            is AnyTlsBean -> "anytls"
            else -> error("Unsupported peer")
        }
        val user = JSONObject().put("password", password)
        if (bean is TuicBean) user.put("uuid", uuid)
        val inbound = JSONObject().put("type", type).put("listen", "127.0.0.1")
            .put("listen_port", bean.serverPort).put("users", JSONArray().put(user))
            .put(
                "tls",
                JSONObject().put("enabled", true).put("certificate_path", cert.toString())
                    .put("key_path", root.resolve("key.pem").toString()),
            )
        val rule = JSONObject().put("ip_cidr", "127.0.0.1/32").put("port", trapPort)
            .put("action", "route").put("outbound", "local").put("override_port", targetPort)
        return JSONObject().put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(JSONObject().put("type", "direct").put("tag", "local")))
            .put("route", JSONObject().put("rules", JSONArray().put(rule).put(JSONObject().put("action", "reject"))))
            .toString()
    }
}
