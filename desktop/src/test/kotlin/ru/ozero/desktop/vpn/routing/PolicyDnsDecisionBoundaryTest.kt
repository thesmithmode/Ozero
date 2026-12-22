package ru.ozero.desktop.vpn.routing

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetEntry

class PolicyDnsDecisionBoundaryTest {
    private val files = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry) = "/rules/${entry.fileName}"
        override fun remotePath(remote: RemoteRuleSet) = "/rules/${remote.id}.srs"
    }

    private fun compile(groups: List<RoutingGroup>, directAllowed: Boolean = true) =
        ru.ozero.shared.routing.RoutingConfigSingboxCompiler.compile(
            config = RoutingConfig(groups, finalAction = RoutingGroupAction.Direct, privateDirect = false),
            activeEngine = RoutingEngineOutbound("engine"),
            files = files,
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            resolveServerTag = "real-dns",
            directAllowed = directAllowed,
        )

    private fun JSONArray.servers() = (0 until length()).map { getJSONObject(it).getString("server") }

    private val mixed = RoutingGroup(
        "mixed", "Mixed", true, RoutingGroupAction.Direct,
        RoutingGroupSources(ruleSets = listOf("geosite:telegram", "geoip:telegram")),
    )
    private val later = RoutingGroup(
        "later", "Later", true, RoutingGroupAction.Direct,
        RoutingGroupSources(domains = listOf("later.example")),
    )

    @Test
    fun `mixed OR sets expose only domain DNS and prevent later direct DNS decisions`() {
        val result = compile(listOf(mixed, later))
        assertTrue(result.usesDirectDns)
        assertEquals(listOf("direct-dns", "fake"), result.dnsRules.servers())
        val dns = result.dnsRules.getJSONObject(0)
        assertEquals(listOf("rs-geosite-telegram"), dns.getJSONArray("rule_set").toList())
        val route = result.routeRules.getJSONObject(1)
        assertEquals(
            listOf("rs-geosite-telegram", "rs-geoip-telegram"),
            route.getJSONArray("rule_set").toList(),
        )
        assertEquals("direct", route.getString("outbound"))
        assertFalse(result.dnsRules.getJSONObject(1).has("domain"))
    }

    @Test
    fun `mixed AND sets cannot choose direct DNS from the domain alone`() {
        val result = compile(listOf(mixed.copy(matchAll = true), later))
        assertFalse(result.usesDirectDns)
        assertEquals(listOf("fake"), result.dnsRules.servers())
        val route = result.routeRules.getJSONObject(1)
        assertEquals("direct", route.getString("outbound"))
        assertEquals(listOf("rs-geosite-telegram", "rs-geoip-telegram"), route.getJSONArray("rule_set").toList())
    }

    @Test
    fun `restricted tunnel suppresses explicit direct DNS while retaining blocked routes`() {
        val blocked = RoutingGroup(
            "blocked", "Blocked", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("blocked.example")),
            dnsMode = RoutingDnsMode.DIRECT,
        )
        val config = RoutingConfig(listOf(blocked), privateDirect = false)
        val result = ru.ozero.shared.routing.RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = RoutingEngineOutbound("engine"),
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            directAllowed = false,
        )
        assertFalse(result.usesDirectDns)
        assertEquals(listOf("fake"), result.dnsRules.servers())
        val rule = result.routeRules.getJSONObject(0)
        assertEquals("block", rule.getString("outbound"))
        assertEquals(listOf("blocked.example"), rule.getJSONArray("domain").toList())
    }
}
