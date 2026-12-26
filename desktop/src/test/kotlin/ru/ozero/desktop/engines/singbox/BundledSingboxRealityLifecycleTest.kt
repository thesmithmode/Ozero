package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.InstalledDnsProbe
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore

/** Local counterpart of the upstream VLESS REALITY example; no public handshake target is used. */
@EnabledOnOs(OS.LINUX)
@Tag("native")
class BundledSingboxRealityLifecycleTest {
    @TempDir
    lateinit var root: Path

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val clientDir get() = root.resolve("client")
    private val peerDir get() = root.resolve("peer")

    @Test
    fun `imported VLESS reality carries local HTTP and DNS and rejects an unrelated key`() {
        val missing = listOf("sing-box", "libcronet.so").filter {
            javaClass.getResource("/native/singbox/linux-x86_64/$it") == null
        }
        if (System.getenv("CI").equals("true", ignoreCase = true)) assertTrue(missing.isEmpty())
        assumeTrue(missing.isEmpty())
        val runtime = BundledSingboxRuntime.extract()
        runtime.use {
            val keys = generateKeys(runtime.executable)
            val unrelated = generateKeys(runtime.executable)
            MockWebServer().use { target ->
                target.useHttps(createLocalTls().socketFactory, false)
                target.start(loopback, 0)
                exerciseLocalServices(runtime.executable, keys, unrelated.publicKey, target.port)
            }
        }
        assertFalse(Files.exists(runtime.runtimeDirectory))
        assertDirectoryEmpty(peerDir)
        assertDirectoryEmpty(clientDir)
    }

    private fun exerciseLocalServices(executable: Path, keys: RealityKeys, wrongKey: String, targetPort: Int) {
        MockWebServer().use { http ->
            http.start(loopback, 0)
            LoopbackDnsResponder().use { dns ->
                exercisePeer(executable, keys, wrongKey, targetPort, http, dns)
            }
        }
    }

    private fun exercisePeer(
        executable: Path,
        keys: RealityKeys,
        wrongKey: String,
        targetPort: Int,
        http: MockWebServer,
        dns: LoopbackDnsResponder,
    ) {
        val peerPort = availablePort()
        val profile = importProfile(peerPort, keys.publicKey)
        DesktopSingboxProcess(executable).use { peer ->
            val state = peer.start(peerConfig(peerPort, targetPort, http.port, dns.port, keys), peerDir)
            assertTrue(state is DesktopSingboxProcess.State.ProcessRunning, state.toString())
            exerciseClient(executable, profile, wrongKey, http, dns)
        }
    }

    private fun exerciseClient(
        executable: Path,
        imported: String,
        wrongKey: String,
        http: MockWebServer,
        dns: LoopbackDnsResponder,
    ) {
        val port = availablePort()
        val config = clientConfig(imported, port)
        SingboxDesktopProxyEngine(executable, clientDir, port).use { engine ->
            engine.start(config).use {
                assertTrue(it.isAlive())
                verifyTraffic(port, http, dns)
            }
            assertDirectoryEmpty(clientDir)
            val altered = JSONObject(config)
            altered.getJSONArray("outbounds").getJSONObject(0).getJSONObject("tls")
                .getJSONObject("reality").put("public_key", wrongKey)
            engine.start(altered.toString()).use {
                val reply = runCatching {
                    throughSocks(port, 80) { socket ->
                        socket.getOutputStream().write("GET /wrong-key HTTP/1.1\r\nHost: local\r\n\r\n".toByteArray())
                        socket.getInputStream().read()
                    }
                }.getOrNull()
                assertTrue(reply == null || reply == -1, "Unrelated REALITY key must not carry traffic")
            }
            assertEquals(1, http.requestCount)
            assertDirectoryEmpty(clientDir)
        }
    }

    private fun verifyTraffic(port: Int, http: MockWebServer, dns: LoopbackDnsResponder) {
        http.enqueue(MockResponse().setBody("routed-reality").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        val response = throughSocks(port, 80) { socket ->
            val request = "GET /reality HTTP/1.1\r\nHost: local\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            socket.getInputStream().bufferedReader().readText()
        }
        assertTrue(response.startsWith("HTTP/1.1 200 OK") && response.endsWith("\r\n\r\nrouted-reality"))
        assertEquals("/reality", http.takeRequest(5, TimeUnit.SECONDS)?.path)
        val previous = dns.answerCount
        val answer = throughSocks(port, InstalledDnsProbe.PORT) { socket ->
            socket.getOutputStream().write(InstalledDnsProbe.query)
            socket.getInputStream().readNBytes(InstalledDnsProbe.response.size)
        }
        assertArrayEquals(InstalledDnsProbe.response, answer)
        assertTrue(dns.answerCount > previous)
    }

    private fun <T> throughSocks(port: Int, destination: Int, block: (Socket) -> T): T {
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, port))).use { socket ->
            socket.soTimeout = 8_000
            socket.connect(InetSocketAddress(loopback, destination), 8_000)
            return block(socket)
        }
    }

    private fun importProfile(port: Int, publicKey: String): String {
        val link = "vless://$uuid@node.example:$port?type=tcp&security=reality" +
            "&sni=reality.local&fp=chrome&pbk=$publicKey&sid=0123456789abcdef&flow=xtls-rprx-vision#Local"
        val store = DesktopSubscriptionStore(root.resolve("settings/subscriptions.json"))
        MockWebServer().use { source ->
            source.start(loopback, 0)
            source.enqueue(MockResponse().setBody(Base64.getEncoder().encodeToString(link.toByteArray())))
            val group = DesktopSubscriptionGroup("fixture", "Local", "http://127.0.0.1:${source.port}/sub")
            val local = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            store.save(listOf(DesktopSubscriptionClient(local, local).refresh(group)))
        }
        val profile = store.load().single().profiles.single().profileJson
        val outbound = JSONObject(profile).getJSONArray("outbounds").getJSONObject(0)
        val tls = outbound.getJSONObject("tls")
        assertEquals("xtls-rprx-vision", outbound.getString("flow"))
        assertEquals("reality.local", tls.getString("server_name"))
        assertFalse(tls.optBoolean("insecure"))
        assertEquals(publicKey, tls.getJSONObject("reality").getString("public_key"))
        assertEquals("0123456789abcdef", tls.getJSONObject("reality").getString("short_id"))
        assertTrue(tls.getJSONObject("utls").getBoolean("enabled"))
        return profile
    }

    private fun clientConfig(profile: String, port: Int): String {
        val config = JSONObject(profile)
        config.getJSONArray("outbounds").getJSONObject(0).put("server", loopback.hostAddress)
        config.getJSONArray("inbounds").getJSONObject(0).put("listen_port", port)
        val resolver = config.getJSONObject("dns")
        val upstream = JSONObject().put("tag", resolver.getString("final")).put("type", "tcp")
            .put("server", loopback.hostAddress).put("server_port", 1053).put("detour", "proxy")
        val local = JSONObject().put("type", "local").put("tag", "dns-local")
        resolver.put("servers", JSONArray().put(upstream).put(local))
        return config.toString()
    }

    private fun peerConfig(port: Int, targetPort: Int, httpPort: Int, dnsPort: Int, keys: RealityKeys) = """
        {
          "inbounds": [{"type":"vless","listen":"127.0.0.1","listen_port":$port,
            "users":[{"uuid":"$uuid","flow":"xtls-rprx-vision"}],
            "tls":{"enabled":true,"server_name":"reality.local","reality":{"enabled":true,
              "handshake":{"server":"127.0.0.1","server_port":$targetPort},
              "private_key":"${keys.privateKey}","short_id":["0123456789abcdef"]}}}],
          "outbounds":[{"type":"direct","tag":"local"}],
          "route":{"rules":[
            {"ip_cidr":"127.0.0.1/32","port":80,"action":"route","outbound":"local","override_port":$httpPort},
            {"ip_cidr":"127.0.0.1/32","port":1053,"action":"route","outbound":"local","override_port":$dnsPort},
            {"action":"reject"}
          ]}
        }
    """.trimIndent()

    private class RealityKeys(val privateKey: String, val publicKey: String)

    private fun generateKeys(executable: Path): RealityKeys {
        val process = ProcessBuilder(executable.toString(), "generate", "reality-keypair")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment()["LD_LIBRARY_PATH"] = executable.parent.toString() }
            .start()
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Key generation timed out")
            assertEquals(0, process.exitValue())
            val lines = process.inputStream.bufferedReader().readLines()
            val privateKey = lines.single { it.startsWith("PrivateKey: ") }.substringAfter(": ")
            val publicKey = lines.single { it.startsWith("PublicKey: ") }.substringAfter(": ")
            assertTrue(privateKey.isNotBlank() && publicKey.isNotBlank())
            return RealityKeys(privateKey, publicKey)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun createLocalTls(): SSLContext {
        val store = root.resolve("target.p12")
        val password = "temporary-test-password"
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", "target", "-keyalg", "RSA", "-keysize", "2048",
            "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password,
            "-keypass", password, "-dname", "CN=Local test", "-ext", "SAN=dns:reality.local",
            "-validity", "2", "-noprompt",
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "TLS fixture creation timed out")
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        val keys = KeyStore.getInstance("PKCS12")
        Files.newInputStream(store).use { keys.load(it, password.toCharArray()) }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(keys, password.toCharArray())
        return SSLContext.getInstance("TLSv1.3").apply { init(managers.keyManagers, null, null) }
    }

    private fun availablePort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    private fun assertDirectoryEmpty(path: Path) {
        assertTrue(Files.list(path).use { it.findAny().isEmpty }, "Session config was not cleaned up")
    }
}
