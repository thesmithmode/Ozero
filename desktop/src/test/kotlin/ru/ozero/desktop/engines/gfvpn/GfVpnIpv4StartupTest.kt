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

class GfVpnIpv4StartupTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `dual stack startup dials resolved addresses and retains TLS hostname`(@TempDir temp: Path) {
        val attempts = mutableListOf<Pair<String, String>>()
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = temp,
            latencyProbe = GfVpnLatencyProbe { 1L },
            maxAttempts = 2,
            ipv4Hosts = mapOf("one.example" to listOf("192.0.2.1", "2001:db8::1")),
            ipv6Enabled = true,
            processStarter = { builder ->
                val config = JSONObject(Files.readString(Path.of(builder.command().last())))
                val outbound = config.getJSONArray("outbounds").getJSONObject(0)
                val address = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                    .getString("address")
                val name = outbound.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName")
                attempts += address to name
                throw IOException("failed")
            },
        )
        val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@one.example:443?type=tcp&security=tls"
        assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(listOf(link))) }
        assertEquals(listOf("192.0.2.1" to "one.example", "2001:db8::1" to "one.example"), attempts)
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }

    @Test
    fun `non IPv4 endpoints are rejected before startup`(@TempDir temp: Path) {
        for (address in listOf("2001:db8::1", "edge.example", "192.0.2.01", "256.0.0.1")) {
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnV2Engine(
                    { error("Unexpected runtime") },
                    temp,
                    ipv4Hosts = mapOf("edge.example" to listOf(address)),
                )
            }
        }
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `failed candidates alternate IPv4 addresses and preserve TLS names`(@TempDir temp: Path) {
        val attempts = mutableListOf<Pair<String, String>>()
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = temp,
            latencyProbe = GfVpnLatencyProbe { 1L },
            maxAttempts = 3,
            ipv4Hosts = mapOf(
                "one.example" to listOf("192.0.2.1", "192.0.2.2"),
                "two.example" to listOf("198.51.100.1"),
            ),
            processStarter = { builder ->
                val config = JSONObject(Files.readString(Path.of(builder.command().last())))
                val outbound = config.getJSONArray("outbounds").getJSONObject(0)
                val address = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                    .getString("address")
                val name = outbound.getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("serverName")
                attempts += address to name
                throw IOException("sensitive runtime detail")
            },
        )
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val links = listOf("one.example", "two.example", "unresolved.example").map {
            "vless://$id@$it:443?type=tcp&security=tls"
        }
        val failure = assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(links)) }
        assertEquals(
            listOf("192.0.2.1" to "one.example", "198.51.100.1" to "two.example", "192.0.2.2" to "one.example"),
            attempts,
        )
        assertTrue(!failure.message.orEmpty().contains("sensitive"))
        assertNull(failure.cause)
        assertNull(engine.activeNode)
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }
}
