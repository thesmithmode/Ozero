package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routing.SingboxPolicyDnsRules
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork

class SingboxPolicyDnsOwnershipTest {
    private val target = DesktopPolicyRuntimeTestTarget("test", 24000, mutableListOf())

    private fun group(
        id: String,
        action: RoutingGroupAction,
        dns: RoutingDnsMode = RoutingDnsMode.AUTO,
        mixed: Boolean = false,
        all: Boolean = false,
    ) = RoutingGroup(
        id, id, true, action,
        RoutingGroupSources(
            domains = listOf("$id.example"),
            ipCidrs = if (mixed) listOf("203.0.113.0/24") else emptyList(),
        ),
        dnsMode = dns,
        matchAll = all,
    )

    private fun build(groups: List<RoutingGroup>, ipv6: Boolean = true): JSONObject =
        JSONObject(
            SingboxPolicyTunConfig.build(
                RoutingConfig(
                    groups,
                    finalAction = RoutingGroupAction.Direct,
                    privateDirect = false,
                    dnsProvider = DnsProvider.CLOUDFLARE,
                ),
                target,
                ipv6Enabled = ipv6,
            ),
        )

    private fun JSONObject.dnsRules(): List<JSONObject> {
        val dns = getJSONObject("dns")
        val rules = dns.getJSONArray("rules")
        SingboxPolicyDnsRules.requireQueryTypeGuards(
            rules,
            "ozero-engine-dns",
            if (dns.optString("strategy") == "ipv4_only") 1 else 0,
        )
        return (0 until rules.length()).map(rules::getJSONObject).filter { it.optString("action") == "route" }
    }

    @Test
    fun `tunnel DNS remains protected when another group explicitly selects direct DNS`() = withRoutingHost("Linux") {
        val root = build(
            listOf(
                group("tunnel", RoutingGroupAction.Direct, RoutingDnsMode.TUNNEL),
                group("direct", RoutingGroupAction.Auto, RoutingDnsMode.DIRECT),
            ),
        )
        val dns = root.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        assertTrue(dns.getBoolean("reverse_mapping"))
        assertEquals("engine", servers.getJSONObject(1).getString("detour"))
        assertFalse(servers.getJSONObject(2).has("detour"))
        assertEquals("cloudflare-dns.com", servers.getJSONObject(2).getJSONObject("tls").getString("server_name"))
        assertEquals(
            listOf("ozero-engine-dns", "ozero-engine-dns", "ozero-direct-dns", "ozero-direct-dns"),
            root.dnsRules().map { it.getString("server") },
        )
        val route = root.getJSONObject("route")
        assertEquals("ozero-engine-dns", route.getString("default_domain_resolver"))
        val outbounds = root.getJSONArray("outbounds")
        val direct = (0 until outbounds.length()).map(outbounds::getJSONObject)
            .single { it.getString("tag") == "direct" }
        assertFalse(direct.has("domain_resolver"))
        SingboxPolicyTunConfig.parse(root.toString(), target)
        direct.put("domain_resolver", "ozero-direct-dns")
        assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(root.toString(), target) }
    }

    @Test
    fun `ambiguous earlier IP conditions prevent later direct DNS even with direct final`() = withRoutingHost("Linux") {
        for (all in listOf(false, true)) {
            val root = build(
                listOf(
                    group("mixed", RoutingGroupAction.Auto, mixed = true, all = all),
                    group("later", RoutingGroupAction.Direct),
                ),
            )
            assertEquals(2, root.getJSONObject("dns").getJSONArray("servers").length())
            assertEquals(listOf("ozero-engine-dns", "ozero-fakeip"), root.dnsRules().map { it.getString("server") })
            assertEquals("direct", root.getJSONObject("route").getString("final"))
        }
    }

    @Test
    fun `process block preserves conservative DNS unless domain rule is first`() = withRoutingHost("Linux") {
        val process = RoutingGroup(
            "process", "Process", true, RoutingGroupAction.Block,
            RoutingGroupSources(processNames = listOf("name-denied")),
        )
        val direct = group("direct", RoutingGroupAction.Direct)
        val conservative = build(listOf(process, direct))
        assertTrue(conservative.dnsRules().none { it.optString("server") == "ozero-direct-dns" })
        assertTrue(conservative.dnsRules().any { it.optString("server") == "ozero-fakeip" })
        SingboxPolicyTunConfig.parse(conservative.toString(), target)

        val domainFirst = build(listOf(direct, process))
        val directRule = domainFirst.dnsRules().single { it.optString("server") == "ozero-direct-dns" }
        assertEquals(listOf("direct.example"), directRule.getJSONArray("domain").toList())
        SingboxPolicyTunConfig.parse(domainFirst.toString(), target)
    }

    @Test
    fun `connection selectors cannot authorize DNS for an AND domain group`() = withRoutingHost("Linux") {
        val sources = listOf(
            RoutingGroupSources(domains = listOf("mixed.example"), ports = listOf(443)),
            RoutingGroupSources(domains = listOf("mixed.example"), networks = listOf(RoutingNetwork.TCP)),
            RoutingGroupSources(domains = listOf("mixed.example"), protocols = listOf("tls")),
            RoutingGroupSources(domains = listOf("mixed.example"), processPaths = listOf("/usr/bin/browser")),
        )
        sources.forEach { source ->
            for (matchAll in listOf(false, true)) {
                val mixed = RoutingGroup(
                    "mixed", "Mixed", true, RoutingGroupAction.Direct, source, matchAll = matchAll,
                )
                val root = build(listOf(mixed, group("later", RoutingGroupAction.Direct)))
                val routes = root.dnsRules()
                val direct = routes.filter { it.optString("server") == "ozero-direct-dns" }
                if (matchAll) {
                    assertTrue(direct.isEmpty())
                } else {
                    assertEquals(1, direct.size)
                    assertEquals(listOf("mixed.example"), direct.single().getJSONArray("domain").toList())
                }
                SingboxPolicyTunConfig.parse(root.toString(), target)
            }
        }
    }

    @Test
    fun `IPv4 only guards AAAA before explicit DNS choices`() = withRoutingHost("Linux") {
        val root = build(listOf(group("direct", RoutingGroupAction.Direct)), ipv6 = false)
        val dns = root.getJSONObject("dns")
        val guard = dns.getJSONArray("rules").getJSONObject(0)
        assertEquals("AAAA", guard.getJSONArray("query_type").getString(0))
        assertEquals("predefined", guard.getString("action"))
        assertEquals("NOERROR", guard.getString("rcode"))
        assertEquals("ipv4_only", dns.getString("strategy"))
        val dnsRoutes = root.dnsRules()
        assertEquals("ozero-engine-dns", dnsRoutes[0].getString("server"))
        assertEquals("ozero-direct-dns", dnsRoutes[1].getString("server"))
        SingboxPolicyTunConfig.parse(root.toString(), target, ipv6Enabled = false)
    }

    @Test
    fun `active bridge remains protected when another engine owns the default route`() {
        val bridge = DesktopPolicyTunBridgeTarget(
            engineId = "warp",
            interfaceName = "ozeroWarp1",
            upstreamHosts = listOf("warp.example"),
            parentHelperLeaseId = "parent-lease",
            supportsIpv6 = false,
        )
        val proxy = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf()) {
            override val supportsIpv6 = true
        }
        val targets = listOf(bridge, proxy)
        val sources = listOf(
            SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList(), defaultEngineId = "masque"),
                bridge, targets,
            ),
            SingboxPolicyTunConfig.build(
                RoutingConfig(finalAction = RoutingGroupAction.engine("masque"), privateDirect = false),
                bridge, targets,
            ),
        )
        for (source in sources) {
            val parsed = SingboxPolicyTunConfig.parse(source, bridge, targets)
            val resolver = JSONObject(source).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
            assertEquals("ozeroWarp1", resolver.getString("bind_interface"))
            assertFalse(resolver.has("detour"))
            assertEquals(listOf("warp.example", "masque.example"), parsed.upstreamHosts)
            assertEquals(listOf("ozeroWarp1"), parsed.permittedEgressInterfaces)
            assertEquals("parent-lease", parsed.parentHelperLeaseId)
            assertFalse(parsed.ipv6Enabled)
            assertTrue(parsed.upstreamIpv6Enabled)
            assertEquals(1, parsed.addresses.size)
            val plan = SingboxPolicyTunRunner.policyRoutePlan(parsed, listOf("192.0.2.1/32"), true, false)
            assertEquals(listOf("ozeroWarp1"), plan.permittedEgressInterfaces)
            assertFalse(plan.tunnelRoutes.any { ':' in it })
            assertTrue("0.0.0.0/1" in plan.tunnelRoutes)
            assertTrue("128.0.0.0/1" in plan.tunnelRoutes)
            val tampered = JSONObject(source)
            tampered.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                .put("bind_interface", "physical0")
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(tampered.toString(), bridge, targets)
            }
        }
    }

    @Test
    fun `active proxy retains its bypass when the default route blocks traffic`() {
        val active = DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf())
        val source = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, emptyList()),
            active,
        )
        val parsed = SingboxPolicyTunConfig.parse(source, active)
        assertEquals(active.upstreamHosts, parsed.upstreamHosts)
        assertFalse(parsed.ipv6Enabled)
        assertEquals(
            "engine",
            JSONObject(source).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                .getString("detour"),
        )
    }
}
