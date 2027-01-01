package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.engines.awaitSingleProxyRoute
import ru.ozero.desktop.engines.withFreshRouteLog
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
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
            withFreshRouteLog {
                exercisePeer(runtime.executable, bean, cert, emptyCertDir, RouteOutbound.valueOf(protocol.uppercase()))
            }
        }
    }

    private class LocalRoute(
        val peer: DesktopSingboxProcess,
        val target: MockWebServer,
        val trap: ServerSocket,
        val expected: RouteOutbound,
    ) {
        val trapPort get() = trap.localPort
    }

    private fun exercisePeer(
        executable: Path, bean: ModernTlsBean, cert: Path, emptyCertDir: Path, expected: RouteOutbound,
    ) {
        MockWebServer().use { target ->
            target.start(loopback, 0)
            ServerSocket(0, 1, loopback).use { trap ->
                DesktopSingboxProcess(executable).use { peer ->
                    LocalRoute(peer, target, trap, expected).startPeer(executable, bean, cert, emptyCertDir)
                }
            }
        }
    }

    private fun LocalRoute.startPeer(
        executable: Path,
        bean: ModernTlsBean,
        cert: Path,
        emptyCertDir: Path,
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
        val state = peer.start(peerConfig(bean, cert, trapPort, target.port), root.resolve("peer"))
        assertTrue(state is DesktopSingboxProcess.State.ProcessRunning, state.toString())
        exerciseClient(executable, bean, cert, emptyCertDir)
    }

    private fun LocalRoute.exerciseClient(
        executable: Path,
        bean: ModernTlsBean,
        cert: Path,
        emptyCertDir: Path,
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
            val failure = CompletableFuture<Pair<RouteNetwork, RouteOutbound>>()
            val stages = RouteStageCounts()
            val diagnostic = if (expected == RouteOutbound.ANYTLS) stages::record else null
            engine.start(config.toString(), diagnostic) { network, hop ->
                failure.complete(network to hop)
            }.use { session ->
                assertTrue(RouteLogs.buffer.events.value.isEmpty())
                val response = request(socksPort, trapPort)
                assertTrue(
                    response.startsWith("HTTP/1.1 200") && response.endsWith("routed-session"),
                    bean.javaClass.simpleName,
                )
                assertEquals("/session", target.takeRequest(5, TimeUnit.SECONDS)?.path)
                val confirmed = if (expected == RouteOutbound.ANYTLS) {
                    runCatching { awaitSingleProxyRoute(RouteNetwork.TCP, expected) }
                } else {
                    Result.success(awaitSingleProxyRoute(RouteNetwork.TCP, expected))
                }
                val beforeStop = RouteLogs.buffer.events.value
                val stagesBeforeStop = stages.snapshot()
                assertAll(
                    { assertNoDirectConnection(trap) },
                    {
                        if (expected == RouteOutbound.ANYTLS) {
                            assertEquals(DesktopSingboxProcess.State.Stopped, peer.stop())
                            assertAll(
                                { assertTrue(session.isAlive()) },
                                { assertTrue(!failure.isDone) },
                                { assertRequestFails(socksPort, trapPort) },
                                { assertEquals(RouteNetwork.TCP to expected, failure.get(5, TimeUnit.SECONDS)) },
                                { assertNoDirectConnection(trap) },
                                { assertTrue(session.isAlive()) },
                                { assertEquals(1, target.requestCount) },
                            )
                        }
                    },
                    { assertEquals(beforeStop, RouteLogs.buffer.events.value) },
                    {
                        val event = confirmed.getOrElse {
                            throw AssertionError(
                                "Route telemetry missing or invalid; beforeStop=$stagesBeforeStop, afterStop=${stages.snapshot()}",
                                it,
                            )
                        }
                        assertEquals(listOf(event), beforeStop)
                    },
                )
            }
        }
    }

    private class RouteStageCounts {
        private val counts = mutableMapOf<DesktopSingboxRoutes.Observation, Int>()

        @Synchronized
        fun record(stage: DesktopSingboxRoutes.Observation) {
            counts[stage] = (counts[stage] ?: 0) + 1
        }

        @Synchronized
        fun snapshot() = DesktopSingboxRoutes.Observation.entries.associateWith { counts[it] ?: 0 }
    }

    private fun assertNoDirectConnection(trap: ServerSocket) {
        trap.soTimeout = 500
        assertThrows(SocketTimeoutException::class.java) { trap.accept().use { } }
    }

    private fun assertRequestFails(socksPort: Int, destinationPort: Int) {
        Socket().use { socket ->
            val input = socket.greet(socksPort)
            val output = socket.getOutputStream()
            val port = byteArrayOf((destinationPort ushr 8).toByte(), destinationPort.toByte())
            output.write(byteArrayOf(5, 1, 0, 1) + loopback.address + port)
            output.flush()
            if (input.connectAccepted()) {
                output.write(sessionRequest)
                output.flush()
                assertEquals(-1, input.readOrReset())
            }
        }
        Socket().use { it.greet(socksPort) }
    }

    private fun Socket.greet(socksPort: Int): DataInputStream {
        connect(InetSocketAddress(loopback, socksPort), 5_000)
        soTimeout = 5_000
        getOutputStream().write(byteArrayOf(5, 1, 0))
        return DataInputStream(getInputStream()).apply {
            assertEquals(5, readUnsignedByte())
            assertEquals(0, readUnsignedByte())
        }
    }

    private fun DataInputStream.connectAccepted(): Boolean {
        val version = readOrReset()
        if (version == -1) return false
        assertEquals(5, version)
        val status = readUnsignedByte()
        assertTrue(status in 0..8)
        assertEquals(0, readUnsignedByte())
        val length = when (readUnsignedByte()) {
            1 -> 4
            3 -> readUnsignedByte()
            4 -> 16
            else -> error("Invalid SOCKS address type")
        }
        readFully(ByteArray(length + 2))
        return status == 0
    }

    // Only the first read after a complete request may report a reset instead of EOF.
    private fun DataInputStream.readOrReset(): Int = try {
        read()
    } catch (_: SocketException) {
        -1
    }

    private val sessionRequest = "GET /session HTTP/1.1\r\nHost: local\r\nConnection: close\r\n\r\n".toByteArray()

    private fun request(socksPort: Int, destinationPort: Int): String =
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, socksPort))).use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(loopback, destinationPort), 10_000)
            socket.getOutputStream().write(sessionRequest)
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
