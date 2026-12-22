package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.SocksCredentials

class GfVpnInputBoundaryTest {
    private val vmess = GfVpnNode(
        GfVpnProtocol.VMESS, "fixture", "edge.example", 443, "b831381d-6324-4d53-ad4f-8cda48b30811",
    )

    @Test
    fun `Xray applies empty transport defaults while preserving explicit Reality fingerprint and TLS names`() {
        fun outbound(node: GfVpnNode) =
            JSONObject(GfVpnRuntimeConfigs.build(node, 1080, SocksCredentials("user", "fixture")))
                .getJSONArray("outbounds").getJSONObject(0)
        val node = vmess.copy(network = "xhttp", security = "tls", hostHeader = "front.example")
        val proxy = outbound(node)
        val user = proxy.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        val stream = proxy.getJSONObject("streamSettings")
        assertEquals("auto", user.getString("security"))
        assertEquals("auto", stream.getJSONObject("xhttpSettings").getString("mode"))
        assertEquals("front.example", stream.getJSONObject("tlsSettings").getString("serverName"))
        val explicit = outbound(node.copy(sni = "sni.example", mode = "stream-up")).getJSONObject("streamSettings")
        assertEquals("sni.example", explicit.getJSONObject("tlsSettings").getString("serverName"))
        assertEquals("stream-up", explicit.getJSONObject("xhttpSettings").getString("mode"))
        val reality = GfVpnShareLinks.parse(
            "vless://${vmess.secret}@edge.example:443?security=reality&pbk=fixture&fp=firefox",
        )
        val settings = outbound(reality).getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals("firefox", settings.getString("fingerprint"))
    }

    @Test
    fun `isolated regional indicators never absorb adjacent text into a country code`() {
        assertEquals("DE", GfVpnCountries.fromName("🇦 Paris DE"))
        assertEquals("GB", GfVpnCountries.fromName("🇿🟢 UK"))
        assertNull(GfVpnCountries.fromName("🇿🇿"))
        assertNull(GfVpnCountries.normalize("XX"))
        assertThrows(IllegalArgumentException::class.java) { vmess.copy(port = 65_536) }
    }

    @Test
    fun `invalid timeouts fail before any runtime resolution`(@TempDir temp: Path) {
        for (timeout in listOf(0L, 600_001L)) {
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnV2Engine({ error("Unexpected runtime") }, temp, startupTimeoutMs = timeout)
            }
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnV2Engine({ error("Unexpected runtime") }, temp, shutdownTimeoutMs = timeout)
            }
        }
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `startup failure removes staged credentials and hides diagnostic causes`(@TempDir temp: Path) {
        val cause = IOException().apply { addSuppressed(IOException("private-value")) }
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = temp,
            latencyProbe = GfVpnLatencyProbe { 1L },
            processStarter = { builder ->
                assertTrue(Files.isRegularFile(builder.directory().toPath().resolve("config.json")))
                throw cause
            },
        )
        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start(GfVpnV2Engine.configJson(listOf("trojan://fixture@edge.example:443")))
        }
        assertNull(failure.cause)
        assertTrue(failure.suppressed.isEmpty())
        assertTrue(failure.message.orEmpty().endsWith("неизвестная ошибка"))
        assertNull(engine.activeNode)
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }
}
