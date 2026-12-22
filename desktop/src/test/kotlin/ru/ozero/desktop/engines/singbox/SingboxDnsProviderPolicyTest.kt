package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class SingboxDnsProviderPolicyTest {
    private val target = DesktopPolicyRuntimeTestTarget("singbox", 24010, mutableListOf())
    private val direct = RoutingGroup(
        "direct", "Direct", true, RoutingGroupAction.Direct,
        RoutingGroupSources(domains = listOf("direct.example")),
    )
    private val config = RoutingConfig(groups = listOf(direct), privateDirect = false)

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `protected providers use numeric bootstrap and verified TLS for both DNS paths`() = withRoutingHost("Linux") {
        for (provider in DnsProvider.entries.filter { it != DnsProvider.ENGINE }) {
            val json = SingboxPolicyTunConfig.build(config.copy(dnsProvider = provider), target, ipv6Enabled = false)
            SingboxPolicyTunConfig.parse(json, target, ipv6Enabled = false)
            val dns = JSONObject(json).getJSONObject("dns")
            val servers = dns.getJSONArray("servers")
            val protected = servers.getJSONObject(1)
            val directDns = servers.getJSONObject(2)
            assertEquals("ipv4_only", dns.getString("strategy"))
            assertEquals("AAAA", dns.getJSONArray("rules").getJSONObject(0).getJSONArray("query_type").getString(0))
            for (server in listOf(protected, directDns)) {
                assertEquals("https", server.getString("type"))
                assertEquals(provider.bootstrapAddress, server.getString("server"))
                assertEquals("/dns-query", server.getString("path"))
                assertEquals(443, server.getInt("server_port"))
                assertTrue(server.getJSONObject("tls").getBoolean("enabled"))
                assertEquals(provider.tlsName, server.getJSONObject("tls").getString("server_name"))
            }
            assertEquals("engine", protected.getString("detour"))
            assertFalse(directDns.has("detour"))
            assertFalse(directDns.has("bind_interface"))
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `resolver tampering and mismatched direct provider are rejected`() = withRoutingHost("Linux") {
        val json = SingboxPolicyTunConfig.build(
            config.copy(dnsProvider = DnsProvider.CLOUDFLARE), target, ipv6Enabled = false,
        )
        val mutations = listOf<(org.json.JSONArray) -> Unit>(
            { it.getJSONObject(1).put("detour", "direct") },
            { it.getJSONObject(1).put("server", "8.8.8.8") },
            { it.getJSONObject(1).put("server_port", "443") },
            { it.getJSONObject(1).getJSONObject("tls").put("enabled", false) },
            { it.getJSONObject(1).getJSONObject("tls").put("insecure", true) },
            { it.getJSONObject(2).put("server", "8.8.8.8") },
            { it.getJSONObject(2).put("detour", "engine") },
            { it.getJSONObject(2).put("tag", it.getJSONObject(1).getString("tag")) },
        )
        for (mutate in mutations) {
            val root = JSONObject(json)
            mutate(root.getJSONObject("dns").getJSONArray("servers"))
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(root.toString(), target, ipv6Enabled = false)
            }
        }
    }
}
