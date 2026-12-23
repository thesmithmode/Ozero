package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RoutingConfig

class SingboxPolicyResourceFailureTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `missing or invalid Wintun manifest closes the already opened DLL`() {
        for (manifest in listOf(null, byteArrayOf(), "{}".toByteArray(), "{".toByteArray())) {
            var closed = false
            val dll = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
            val destination = root.resolve("wintun.dll")
            assertThrows(Exception::class.java) {
                SingboxPolicyTunRunner.copyWintunRuntime(destination) { name ->
                    if (name.endsWith(".dll")) dll else manifest?.inputStream()
                }
            }
            assertTrue(closed)
            assertFalse(Files.exists(destination))
        }
    }

    @Test
    fun `bridge DNS cannot be detached or rebound to a different interface`() {
        val target = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
        val source = SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target)
        for (binding in listOf("eth0", "", "lo")) {
            val config = JSONObject(source)
            val servers = config.getJSONObject("dns").getJSONArray("servers")
            val resolver = (0 until servers.length()).map { servers.getJSONObject(it) }
                .single { it.has("bind_interface") }
            resolver.put("bind_interface", binding)
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), target)
            }
        }
        val config = JSONObject(source)
        val rules = config.getJSONObject("route").getJSONArray("rules")
        rules.put(JSONObject().put("action", "resolve").put("server", "direct"))
        assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(config.toString(), target) }
    }

    @Test
    fun `wireguard endpoint peers are included in protected upstream bypasses`() {
        val config = JSONObject(
            """
            {
                "inbounds": [{"type": "socks", "listen": "127.0.0.1", "listen_port": 1080}],
                "outbounds": [{"type": "direct"}],
                "endpoints": [{
                    "type": "wireguard",
                    "peers": [
                        {"address": "PEER.Example."},
                        {"address": "192.0.2.8"},
                        {"address": "peer.example"}
                    ]
                }]
            }
            """.trimIndent(),
        )
        assertEquals(
            listOf("peer.example", "192.0.2.8"),
            SingboxDesktopConfigInspector.inspect(config.toString()).upstreamHosts,
        )
        config.getJSONArray("endpoints").put("invalid")
        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(config.toString())
        }
    }
}
