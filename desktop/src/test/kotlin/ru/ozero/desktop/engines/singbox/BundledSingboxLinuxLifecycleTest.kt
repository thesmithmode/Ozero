package ru.ozero.desktop.engines.singbox

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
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
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.engines.warp.WarpSocksSocketFactory
import ru.ozero.desktop.vpn.core.SocksCredentials

@EnabledOnOs(OS.LINUX)
@Tag("native")
class BundledSingboxLinuxLifecycleTest {
    @TempDir
    lateinit var root: Path

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val uuid = "00000000-0000-4000-8000-000000000001"
    private val clientDirectory get() = root.resolve("client")
    private val peerDirectory get() = root.resolve("peer")

    @Test
    fun `bundled VLESS client recovers HTTP and DNS after crash without leaking session configs`() {
        requireBundledRuntime()
        val runtime = BundledSingboxRuntime.extract()
        runtime.use {
            MockWebServer().use { http ->
                http.start(loopback, 0)
                LoopbackDnsResponder().use { dns ->
                    exercisePeer(runtime.executable, http, dns)
                }
            }
        }
        assertFalse(Files.exists(runtime.runtimeDirectory))
        assertEmpty(peerDirectory)
        assertEmpty(clientDirectory)
    }

    @Test
    fun `desktop server test measures actual routed traffic in every batch and does not report dead proxy healthy`() {
        requireBundledRuntime()
        BundledSingboxRuntime.extract().use { peerRuntime ->
            MockWebServer().use { http ->
                http.start(loopback, 0)
                repeat(33) { http.enqueue(MockResponse().setResponseCode(204).setSocketPolicy(SocketPolicy.KEEP_OPEN)) }
                val port = availablePort()
                DesktopSingboxProcess(peerRuntime.executable).use { peer ->
                    val state = peer.start(peerConfig(port, http.port, 1053), peerDirectory)
                    assertTrue(state is DesktopSingboxProcess.State.ProcessRunning, state.toString())
                    exerciseDesktopServerProbe(http, port)
                }
            }
        }
    }

    private fun exerciseDesktopServerProbe(http: MockWebServer, port: Int) {
        val profile = fetchProfile(port)
        val closedPort = generateSequence(::availablePort).first { it != port }
        val profiles = (1..33).map { probeCandidate(profile, it, port) } + probeCandidate(profile, 34, closedPort)
        val results = LinkedHashMap<String, DesktopServerProbeResult>()
        val runner = DesktopSingboxServerProbe(probe = ::measureLocalProbe)
        runner.run(profiles, ipv6Enabled = false, timeoutSeconds = 3) { results.putAll(it) }
        assertEquals(profiles.map { it.id }.toSet(), results.keys)
        assertTrue(
            profiles.take(33).all { results[it.id]?.isSuccessful == true },
            "Received ${http.requestCount} routed requests; results=$results",
        )
        assertFalse(results.getValue("test-34").isSuccessful)
        assertEquals(33, http.requestCount)
        assertFalse(runner.busy)
        assertTrue(runner.stopAndClose())
    }

    private fun probeCandidate(profile: String, index: Int, endpoint: Int): DesktopSubscriptionProfile {
        val json = JSONObject(profile)
        json.getJSONArray("outbounds").getJSONObject(0)
            .put("server", loopback.hostAddress).put("server_port", endpoint)
        return DesktopSubscriptionProfile("test-$index", "test-$index", json.toString())
    }

    private fun measureLocalProbe(
        socksPort: Int,
        timeout: Int,
        credentials: SocksCredentials,
        cancellation: ru.ozero.enginesingbox.RoutedProbeCancellation,
    ): DesktopServerProbeResult {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(loopback, socksPort), timeout)
            socket.soTimeout = timeout
            socket.getOutputStream().write(byteArrayOf(5, 1, 0))
            assertEquals(5, socket.getInputStream().read())
            assertEquals(255, socket.getInputStream().read(), "Probe listeners must reject unauthenticated SOCKS")
        }
        val probe = SingboxHttp204RoutedProbe(
            probeUrl = URL("http://127.0.0.1/generate_204"),
            fallbackProbeUrls = emptyList(),
            timeoutMs = timeout,
            routedSocket = { _, port ->
                WarpSocksSocketFactory(port, credentials.username, credentials.password, timeout).createSocket()
            },
        )
        return DesktopServerProbeResult.from(
            probe.probeUntil(
                socksPort,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.toLong()),
                cancellation,
            ),
        )
    }

    private fun requireBundledRuntime() {
        val missing = listOf("sing-box", "libcronet.so").filter {
            javaClass.getResource("/native/singbox/linux-x86_64/$it") == null
        }
        val message = "Missing $missing. Run python desktop/scripts/native/singbox/stage.py --target linux-x86_64"
        if (System.getenv("CI").equals("true", ignoreCase = true)) assertTrue(missing.isEmpty(), message)
        assumeTrue(missing.isEmpty(), message)
    }

    private fun exercisePeer(executable: Path, http: MockWebServer, dns: LoopbackDnsResponder) {
        val upstreamPort = availablePort()
        val profile = fetchProfile(upstreamPort)
        DesktopSingboxProcess(executable).use { peer ->
            val started = peer.start(peerConfig(upstreamPort, http.port, dns.port), peerDirectory)
            assertTrue(started is DesktopSingboxProcess.State.ProcessRunning, started.toString())
            val socksPort = availablePort()
            val children = mutableListOf<Process>()
            SingboxDesktopProxyEngine(executable, clientDirectory, socksPort, processStarter = { builder ->
                startParentBoundProcess(builder).also { child ->
                    if ("run" in builder.command()) children.add(child)
                }
            }).use { engine ->
                exerciseClient(engine, children, clientConfig(profile, socksPort), socksPort, http, dns)
            }
        }
    }

    private fun exerciseClient(
        engine: SingboxDesktopProxyEngine,
        children: List<Process>,
        config: String,
        socksPort: Int,
        http: MockWebServer,
        dns: LoopbackDnsResponder,
    ) {
        assertThrows(IllegalArgumentException::class.java) { engine.start("{broken") }
        assertTrue(children.isEmpty())
        assertTrue(Files.notExists(clientDirectory, LinkOption.NOFOLLOW_LINKS))
        val first = engine.start(config)
        verifyTraffic(socksPort, http, dns, "original")
        children.single().destroyForcibly()
        val exit = requireNotNull(first.onExit).toCompletableFuture().get(10, TimeUnit.SECONDS)
        assertNotEquals(0, exit)
        assertFalse(first.isAlive())
        assertEmpty(clientDirectory)

        val replacement = engine.start(config)
        first.close()
        assertEquals(2, children.size)
        assertTrue(replacement.isAlive())
        assertTrue(children.last().isAlive)
        verifyTraffic(socksPort, http, dns, "replacement")
        replacement.close()
        assertFalse(children.last().isAlive)
        assertEmpty(clientDirectory)
    }

    private fun verifyTraffic(port: Int, http: MockWebServer, dns: LoopbackDnsResponder, marker: String) {
        http.enqueue(MockResponse().setBody(marker).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        throughSocks(port, 80) { socket ->
            val request = "GET /$marker HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            val response = socket.getInputStream().bufferedReader().readText()
            assertTrue(response.startsWith("HTTP/1.1 200 OK") && response.endsWith("\r\n\r\n$marker"), response)
        }
        assertEquals("/$marker", http.takeRequest(5, TimeUnit.SECONDS)?.path)
        val previous = dns.answerCount
        throughSocks(port, InstalledDnsProbe.PORT) { socket ->
            socket.getOutputStream().write(InstalledDnsProbe.query)
            val input = socket.getInputStream()
            val response = InstalledDnsProbe.response
            val actual = input.readNBytes(response.size)
            assertArrayEquals(response, actual)
        }
        assertTrue(dns.answerCount > previous)
    }

    private fun throughSocks(port: Int, destination: Int, request: (Socket) -> Unit) {
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, port))).use { socket ->
            socket.soTimeout = 8_000
            socket.connect(InetSocketAddress(loopback, destination), 8_000)
            request(socket)
        }
    }

    private fun availablePort() = ServerSocket(0, 1, loopback).use { it.localPort }

    private fun assertEmpty(directory: Path) {
        assertTrue(Files.list(directory).use { it.findAny().isEmpty }, "Leaked config in $directory")
    }

    private fun fetchProfile(port: Int): String {
        val store = DesktopSubscriptionStore(root.resolve("settings/subscriptions.json"))
        assertTrue(store.load().isEmpty())
        val link = "vless://$uuid@node.example:$port?security=none&encryption=none&type=tcp#Local"
        MockWebServer().use { source ->
            source.start(loopback, 0)
            source.enqueue(MockResponse().setBody(Base64.getEncoder().encodeToString(link.toByteArray())))
            val group = DesktopSubscriptionGroup("fixture", "Local", "http://127.0.0.1:${source.port}/sub")
            val local = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val refreshed = DesktopSubscriptionClient(local, local).refresh(group)
            store.save(listOf(refreshed))
            assertEquals(refreshed, store.load().single())
        }
        val profile = store.load().single().profiles.single().profileJson
        assertEquals(listOf("node.example"), SingboxDesktopProfile.parse(profile).upstreamHosts)
        return profile
    }

    private fun clientConfig(profile: String, port: Int): String {
        val config = JSONObject(profile)
        // Subscription validation deliberately rejects loopback nodes. Redirect only the parsed test copy.
        config.getJSONArray("outbounds").getJSONObject(0).put("server", loopback.hostAddress)
        config.getJSONArray("inbounds").getJSONObject(0).put("listen_port", port)
        val resolver = config.getJSONObject("dns")
        val upstream = JSONObject()
            .put("tag", resolver.getString("final"))
            .put("type", "tcp")
            .put("server", loopback.hostAddress)
            .put("server_port", 1053)
            .put("detour", "proxy")
        val local = JSONObject().put("type", "local").put("tag", "dns-local")
        resolver.put("servers", JSONArray().put(upstream).put(local))
        return config.toString()
    }

    // Only the VLESS peer knows the actual destination ports. Direct requests cannot satisfy the assertions.
    private fun peerConfig(port: Int, httpPort: Int, dnsPort: Int) = """
        {
          "inbounds": [{"type":"vless","listen":"127.0.0.1","listen_port":$port,"users":[{"uuid":"$uuid"}]}],
          "outbounds": [{"type":"direct","tag":"local"}],
          "route": {"rules":[
            {"ip_cidr":"127.0.0.1/32","port":80,"action":"route","outbound":"local","override_port":$httpPort},
            {"ip_cidr":"127.0.0.1/32","port":1053,"action":"route","outbound":"local","override_port":$dnsPort},
            {"action":"reject"}
          ]}
        }
    """.trimIndent()
}
