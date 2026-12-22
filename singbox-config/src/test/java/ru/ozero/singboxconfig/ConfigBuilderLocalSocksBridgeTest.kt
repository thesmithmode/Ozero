package ru.ozero.singboxconfig

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConfigBuilderLocalSocksBridgeTest {
    @Test
    fun `proxy bridge routes through the supplied loopback SOCKS endpoint`() {
        val config = JSONObject(ConfigBuilder.buildLocalSocksBridgeConfig(1080, listenPort = 2080))
        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)

        assertEquals("socks", inbound.getString("type"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(2080, inbound.getInt("listen_port"))
        assertEquals("socks", outbound.getString("type"))
        assertEquals("127.0.0.1", outbound.getString("server"))
        assertEquals(1080, outbound.getInt("server_port"))
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
    }

    @Test
    fun `vpn bridge retains tun and adds a loopback probe listener`() {
        val config = JSONObject(
            ConfigBuilder.buildLocalSocksBridgeConfig(1080, probeSocksPort = 2080, ipv6Enabled = false),
        )
        val inbounds = config.getJSONArray("inbounds")
        assertEquals("tun", inbounds.getJSONObject(0).getString("type"))
        assertEquals("socks", inbounds.getJSONObject(1).getString("type"))
        assertEquals(2080, inbounds.getJSONObject(1).getInt("listen_port"))
        assertEquals("ipv4_only", config.getJSONObject("dns").getString("strategy"))
    }

    @Test
    fun `bridge rejects invalid or conflicting listeners`() {
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildLocalSocksBridgeConfig(0) }
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildLocalSocksBridgeConfig(1080, listenPort = 1080) }
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildLocalSocksBridgeConfig(1080, listenPort = 2080, probeSocksPort = 3080)
        }
    }

    @Test
    fun `bridge enforces both port boundaries for each socket`() {
        for (port in listOf(-1, 0, 65_536)) {
            assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildLocalSocksBridgeConfig(port) }
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildLocalSocksBridgeConfig(1080, listenPort = port)
            }
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildLocalSocksBridgeConfig(1080, probeSocksPort = port)
            }
        }
        for (port in listOf(1, 65_535)) {
            val config = JSONObject(ConfigBuilder.buildLocalSocksBridgeConfig(1080, listenPort = port))
            assertEquals(port, config.getJSONArray("inbounds").getJSONObject(0).getInt("listen_port"))
        }
    }

}
