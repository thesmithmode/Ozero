package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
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
    fun `enterprise DNS is resolved only by the endpoint over TCP and SOCKS`() = withRoutingHost("Linux") {
        val enterprise = object : DesktopPolicyTunOutboundTarget by target {
            override val enterpriseDns = true
        }
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val generated = SingboxPolicyTunConfig.build(policy, enterprise, ipv6Enabled = false)
        val parsed = SingboxPolicyTunConfig.parse(generated, enterprise, ipv6Enabled = false)
        assertEquals("203.0.113.53", parsed.dnsServerAddress)
        assertEquals(parsed.dnsServerAddress, policyProbeDnsAddress(enterprise, "1.1.1.1"))
        assertEquals("1.1.1.1", policyProbeDnsAddress(target, "1.1.1.1"))
        val dns = JSONObject(generated).getJSONObject("dns")
        val server = dns.getJSONArray("servers").getJSONObject(1)
        assertEquals("tcp", server.getString("type"))
        assertEquals("203.0.113.53", server.getString("server"))
        assertEquals("engine", server.getString("detour"))
        for (mutate in listOf<(JSONObject) -> Unit>(
            { it.put("server", "8.8.8.8") }, { it.put("type", "udp") }, { it.put("detour", "direct") },
        )) {
            val altered = JSONObject(generated)
            mutate(altered.getJSONObject("dns").getJSONArray("servers").getJSONObject(1))
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(altered.toString(), enterprise, ipv6Enabled = false)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.build(config, enterprise, ipv6Enabled = false)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Opera engine DNS uses protected HTTPS and leaves direct DNS unchanged`() = withRoutingHost("Linux") {
        val opera = DesktopPolicyRuntimeTestTarget("opera", 24011, mutableListOf())
        val json = SingboxPolicyTunConfig.build(config, opera, ipv6Enabled = false)
        SingboxPolicyTunConfig.parse(json, opera, ipv6Enabled = false)
        val servers = JSONObject(json).getJSONObject("dns").getJSONArray("servers")
        val protected = servers.getJSONObject(1)
        assertEquals("https", protected.getString("type"))
        assertEquals("1.1.1.1", protected.getString("server"))
        assertEquals(443, protected.getInt("server_port"))
        assertEquals("/dns-query", protected.getString("path"))
        assertEquals("cloudflare-dns.com", protected.getJSONObject("tls").getString("server_name"))
        assertTrue(protected.getJSONObject("tls").getBoolean("enabled"))
        assertEquals("engine", protected.getString("detour"))
        assertEquals("udp", servers.getJSONObject(2).getString("type"))
        assertEquals(SingboxPolicyTunConfig.DIRECT_DNS_ADDRESS, servers.getJSONObject(2).getString("server"))
        assertFalse(servers.getJSONObject(2).has("detour"))
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `legacy Opera policy uses protected HTTPS while other engines retain UDP`() = withRoutingHost("Linux") {
        val opera = DesktopPolicyRuntimeTestTarget("opera", 24011, mutableListOf())
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        for ((target, expectedType) in listOf(opera to "https", target to "udp")) {
            val json = SingboxPolicyTunConfig.build(policy, target, ipv6Enabled = false)
            SingboxPolicyTunConfig.parse(json, target, ipv6Enabled = false)
            val server = JSONObject(json).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
            assertEquals(expectedType, server.getString("type"))
            assertEquals("engine", server.getString("detour"))
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Opera respects explicit DNS providers and rejects unprotected resolver changes`() = withRoutingHost("Linux") {
        val opera = DesktopPolicyRuntimeTestTarget("opera", 24011, mutableListOf())
        for (provider in DnsProvider.entries.filter { it != DnsProvider.ENGINE }) {
            val json = SingboxPolicyTunConfig.build(config.copy(dnsProvider = provider), opera, ipv6Enabled = false)
            SingboxPolicyTunConfig.parse(json, opera, ipv6Enabled = false)
            val servers = JSONObject(json).getJSONObject("dns").getJSONArray("servers")
            assertEquals(provider.bootstrapAddress, servers.getJSONObject(1).getString("server"))
            assertEquals(provider.bootstrapAddress, servers.getJSONObject(2).getString("server"))
        }
        val root = JSONObject(SingboxPolicyTunConfig.build(config, opera, ipv6Enabled = false))
        root.getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("detour", "direct")
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(root.toString(), opera, ipv6Enabled = false)
        }
    }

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
