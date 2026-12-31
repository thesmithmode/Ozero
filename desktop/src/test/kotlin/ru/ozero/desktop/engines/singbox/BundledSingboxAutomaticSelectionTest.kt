package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.VLESSBean

@EnabledOnOs(OS.LINUX)
@Tag("native")
class BundledSingboxAutomaticSelectionTest {
    @TempDir
    lateinit var root: Path
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val uuid = "00000000-0000-4000-8000-000000000001"

    @Test
    fun `automatic selection routes traffic through the second server when the first is unavailable`() {
        requireBundledRuntime()
        BundledSingboxRuntime.extract().use { runtime ->
            MockWebServer().use { target ->
                target.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                        "/generate_204" -> MockResponse().setResponseCode(204)
                        "/traffic" -> MockResponse().setBody("selected-second")
                            .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                target.start(loopback, 0)
                exercisePeer(runtime.executable, target)
            }
        }
    }

    private fun exercisePeer(executable: Path, target: MockWebServer) {
        ServerSocket(0, 1, loopback).use { directTrap ->
            val peerPort = availableSingboxTestPort(directTrap.localPort, target.port)
            DesktopSingboxProcess(executable).use { peer ->
                val config = peerConfig(peerPort, directTrap.localPort, target.port)
                val started = peer.start(config, root.resolve("peer"))
                assertTrue(started is DesktopSingboxProcess.State.ProcessRunning, started.toString())
                exerciseSelection(executable, peerPort, directTrap.localPort, target)
            }
        }
    }

    private fun exerciseSelection(executable: Path, peerPort: Int, destinationPort: Int, target: MockWebServer) {
        val profiles = listOf(
            profile("first", "first.example", peerPort),
            profile("second", "second.example", peerPort),
        )
        val group = DesktopSubscriptionGroup("fixture", "Local", "https://source.example/list", profiles = profiles)
        val plan = createDesktopSingboxAutomaticPlan(listOf(group), emptyList(), false, group.id)
        assertEquals(2, plan.candidateCount)
        val config = JSONObject(plan.profile.sourceJson)
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("urltest", outbound.getString("type"))
        assertEquals(listOf("proxy-0", "proxy-1"), outbound.getJSONArray("outbounds").toList())
        assertEquals("https://www.gstatic.com/generate_204", outbound.getString("url"))
        outbound.put("url", "http://127.0.0.1:$destinationPort/generate_204")
        val outbounds = config.getJSONArray("outbounds")
        listOf("first.example" to "127.0.0.2", "second.example" to "127.0.0.1").forEachIndexed { index, (host, ip) ->
            val candidate = outbounds.getJSONObject(index + 1)
            assertEquals("proxy-$index", candidate.getString("tag"))
            assertEquals(host, candidate.getString("server"))
            candidate.put("server", ip)
            assertEquals(ip, candidate.getString("server"))
        }
        val socksPort = availableSingboxTestPort(peerPort, destinationPort, target.port)
        config.getJSONArray("inbounds").getJSONObject(0).put("listen_port", socksPort)
        SingboxDesktopProxyEngine(executable, root.resolve("client"), socksPort).use { engine ->
            engine.start(config.toString()).use {
                assertRoutedTraffic(socksPort, destinationPort, target)
            }
        }
    }

    private fun assertRoutedTraffic(socksPort: Int, destinationPort: Int, target: MockWebServer) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        var response = ""
        var lastFailure: IOException? = null
        while (System.nanoTime() < deadline) {
            try {
                response = request(socksPort, destinationPort)
                if (response.startsWith("HTTP/1.1 200") && response.endsWith("selected-second")) break
            } catch (failure: IOException) {
                lastFailure = failure
            }
            Thread.sleep(100)
        }
        assertTrue(
            response.startsWith("HTTP/1.1 200") && response.endsWith("selected-second"),
            "Response: $response; last connection failure: $lastFailure",
        )
        val paths = mutableListOf<String?>()
        while (true) paths.add(target.takeRequest(1, TimeUnit.SECONDS)?.path ?: break)
        assertTrue("/generate_204" in paths, "URLTest did not reach the local health endpoint: $paths")
        assertTrue("/traffic" in paths, "No traffic reached the local target: $paths")
    }

    private fun profile(id: String, host: String, port: Int): DesktopSubscriptionProfile {
        val bean = VLESSBean().apply {
            uuid = this@BundledSingboxAutomaticSelectionTest.uuid
            serverAddress = host
            serverPort = port
            type = "tcp"
            security = "none"
        }
        val config = ConfigBuilder.buildProfileChainProxyConfig(bean, emptyList(), 10818, ipv6Enabled = false)
        return DesktopSubscriptionProfile(id, id, config)
    }

    private fun request(socksPort: Int, destinationPort: Int): String =
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, socksPort))).use { socket ->
            socket.soTimeout = 2_000
            socket.connect(InetSocketAddress(loopback, destinationPort), 2_000)
            val request = "GET /traffic HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            socket.getInputStream().bufferedReader().readText()
        }

    private fun peerConfig(port: Int, destinationPort: Int, targetPort: Int) = """
        {
          "inbounds": [{"type":"vless","listen":"127.0.0.1","listen_port":$port,"users":[{"uuid":"$uuid"}]}],
          "outbounds": [{"type":"direct","tag":"local"}],
          "route": {"rules":[
            {"ip_cidr":"127.0.0.1/32","port":$destinationPort,"action":"route","outbound":"local","override_port":$targetPort},
            {"action":"reject"}
          ]}
        }
    """.trimIndent()
}
