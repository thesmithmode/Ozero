package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler as SharedRoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

class RoutingConfigRoundTripCompilationTest {
    private val engine = RoutingEngineOutbound("engine")
    private val ipv6 = requireNotNull(DesktopRoutingConfigJson.canonicalCidr("2001:db8::/32"))
    private val missing = RemoteRuleSet("missing", "https://example.org/missing.srs", RuleSetKind.IP)
    private val unavailable = RoutingGroup(
        "missing", "Missing", false, RoutingGroupAction.Direct,
        RoutingGroupSources(remoteRuleSets = listOf(missing)),
    )
    private val ip = RoutingGroup(
        "ip", "IPv6", true, RoutingGroupAction.Block,
        RoutingGroupSources(ipCidrs = listOf(ipv6)),
    )
    private val app = RoutingGroup(
        "app", "App", true, RoutingGroupAction.Auto,
        RoutingGroupSources(processNames = listOf("org.example.app")),
    )
    private val domain = RoutingGroup(
        "domain", "Domain", true, RoutingGroupAction.Auto,
        RoutingGroupSources(domains = listOf("example.org")),
        dnsMode = RoutingDnsMode.DIRECT,
    )
    private val config = RoutingConfig(
        listOf(unavailable, ip, app, domain),
        privateDirect = false,
        dnsProvider = DnsProvider.QUAD9,
    )

    private fun compile(config: RoutingConfig, android: Boolean = false) = SharedRoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = engine,
        files = RoutingRuleSetFiles.None,
        fakeipServerTag = "fake",
        directDnsServerTag = "direct-dns",
        resolveServerTag = "real-dns",
        android = android,
    )

    @Test
    fun `saved order preserves IPv6 routing and conservative DNS on both platforms`() {
        val restored = DesktopRoutingConfigJson.fromJson(DesktopRoutingConfigJson.toJson(config))
        assertEquals(config, restored)
        val desktop = compile(restored)
        val routes = desktop.routeRules
        assertEquals("resolve", routes.getJSONObject(0).getString("action"))
        assertEquals("real-dns", routes.getJSONObject(0).getString("server"))
        assertEquals(ipv6, routes.getJSONObject(1).getJSONArray("ip_cidr").getString(0))
        assertEquals("block", routes.getJSONObject(1).getString("outbound"))
        assertEquals("org.example.app", routes.getJSONObject(2).getJSONArray("process_name").getString(0))
        assertEquals("example.org", routes.getJSONObject(3).getJSONArray("domain").getString(0))
        assertEquals("fake", desktop.dnsRules.getJSONObject(0).getString("server"))
        assertFalse(desktop.usesDirectDns)
        assertTrue(desktop.ruleSets.length() == 0)

        val android = compile(restored, android = true)
        assertEquals(ipv6, android.routeRules.getJSONObject(0).getJSONArray("ip_cidr").getString(0))
        assertEquals("org.example.app", android.routeRules.getJSONObject(1).getJSONArray("package_name").getString(0))
        assertFalse(android.usesDirectDns)
    }

    @Test
    fun `enabling an unavailable list fails after reload and reordering changes DNS eligibility`() {
        val enabled = config.copy(groups = listOf(unavailable.copy(enabled = true), ip, app, domain))
        val restored = DesktopRoutingConfigJson.fromJson(DesktopRoutingConfigJson.toJson(enabled))
        for (android in listOf(false, true)) {
            assertThrows(IllegalArgumentException::class.java) { compile(restored, android) }
        }
        val reordered = compile(config.copy(groups = listOf(domain, ip, app, unavailable)))
        assertTrue(reordered.usesDirectDns)
        assertEquals("direct-dns", reordered.dnsRules.getJSONObject(0).getString("server"))
        assertEquals("fake", reordered.dnsRules.getJSONObject(1).getString("server"))
        assertEquals("example.org", reordered.routeRules.getJSONObject(1).getJSONArray("domain").getString(0))
    }
}
