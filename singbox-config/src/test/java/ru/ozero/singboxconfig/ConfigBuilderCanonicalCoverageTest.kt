package ru.ozero.singboxconfig

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ConfigBuilderCanonicalCoverageTest {
    @Test
    fun `canonical chain builders serialize wrappers and optional upstream`() {
        val selected = ConfigBuilder.canonicalBean(vless("selected.example"))
        val wrappers = listOf(vmess("first.example"), trojan("last.example"))

        val full = ConfigBuilder.buildChainConfigFromCanonical(
            bean = selected,
            socksPort = 2090,
            upstream = null,
        )
        val withUpstream = ConfigBuilder.buildChainConfigFromCanonical(
            bean = selected,
            socksPort = 2090,
            upstream = ConfigBuilder.Upstream("127.0.0.1", 1080),
        )
        val profile = ConfigBuilder.buildProfileChainConfigFromCanonical(selected, wrappers)
        val emptyWrapperProxy = ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
            selected = selected,
            wrappers = emptyList(),
            socksPort = 2091,
        )
        val wrappedProxy = ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
            selected = selected,
            wrappers = wrappers,
            socksPort = 2092,
        )

        assertContains(full, "\"listen_port\":2090")
        assertFalse(full.contains("\"tag\":\"upstream\""))
        assertContains(withUpstream, "\"tag\":\"upstream\"")
        assertContains(profile, "\"tag\":\"chain-0\"")
        assertContains(profile, "\"tag\":\"chain-1\"")
        assertContains(profile, "\"detour\":\"chain-1\"")
        assertContains(emptyWrapperProxy, "\"listen_port\":2091")
        assertFalse(emptyWrapperProxy.contains("\"detour\":\"chain-0\""))
        assertContains(wrappedProxy, "\"listen_port\":2092")
        assertContains(wrappedProxy, "\"detour\":\"chain-1\"")
    }

    @Test
    fun `single admission and common chain implementation preserve exact graph across supported protocols`() {
        val beans = listOf(
            vless("vless.example").apply {
                type = " RAW "
                security = "NONE"
            },
            vmess("vmess.example").apply {
                type = " WebSocket "
                path = "/socket"
            },
            trojan("trojan.example").apply { security = "TLS" },
            ShadowsocksBean().apply {
                serverAddress = "ss.example"
                serverPort = 443
                method = "aes-128-gcm"
                password = "synthetic"
            },
        )
        for (selected in beans) {
            val admitted = assertNotNull(ConfigBuilder.supportedCanonicalBean(selected))
            for (wrappers in listOf(emptyList(), beans.filterNot { it === selected })) {
                assertEquals(
                    ConfigBuilder.buildProfileChainConfig(selected, wrappers, ipv6Enabled = false),
                    ConfigBuilder.buildProfileChainConfigFromCanonical(admitted, wrappers, ipv6Enabled = false),
                )
                assertEquals(
                    ConfigBuilder.buildProfileChainProxyConfig(selected, wrappers, 10818, ipv6Enabled = true),
                    ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                        admitted, wrappers, 10818, ipv6Enabled = true,
                    ),
                )
            }
        }
        assertNull(ConfigBuilder.supportedCanonicalBean(vless("bad.example").apply { type = "quic" }))
        assertNull(ConfigBuilder.supportedCanonicalBean(vless("bad.example").apply { serverPort = 0 }))
    }

    @Test
    fun `canonical builders reject unsupported selected profile and wrapper`() {
        val unsupported = ConfigBuilder.canonicalBean(vless("unsupported.example").apply { type = "quic" })
        val supported = ConfigBuilder.canonicalBean(vless("proxy.example"))

        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildSingboxConfigFromCanonical(unsupported)
        }
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildChainConfigFromCanonical(unsupported, socksPort = 2090)
        }
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildProfileChainConfigFromCanonical(unsupported, wrappers = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                supported,
                wrappers = listOf(vless("wrapper.example").apply { type = "quic" }),
                socksPort = 2090,
            )
        }
    }

    @Test
    fun `auto config accepts its outbound limit and rejects one additional profile`() {
        val atLimit = List(50) { vless("proxy-$it.example") }
        val json = ConfigBuilder.buildSingboxAutoConfig(atLimit)

        assertContains(json, "\"tag\":\"proxy-49\"")
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildSingboxAutoConfig(atLimit + vless("overflow.example"))
        }
    }

    private fun vless(server: String) = VLESSBean().apply {
        serverAddress = server
        serverPort = 443
        uuid = "00000000-0000-0000-0000-000000000001"
        type = "tcp"
    }

    private fun vmess(server: String) = VMessBean().apply {
        serverAddress = server
        serverPort = 443
        uuid = "00000000-0000-0000-0000-000000000002"
        type = "tcp"
    }

    private fun trojan(server: String) = TrojanBean().apply {
        serverAddress = server
        serverPort = 443
        password = "password"
        type = "tcp"
    }
}
