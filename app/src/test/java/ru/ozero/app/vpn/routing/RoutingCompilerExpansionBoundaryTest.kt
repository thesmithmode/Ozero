package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RoutingCompilerExpansionBoundaryTest {
    @Test
    fun `largest accepted domain expansion preserves every dns rule and final fallback`() {
        val result = compile(expandedPolicy(lastFields = 3))
        assertEquals(1020, result.routeRules.length())
        assertEquals(1020, result.dnsRules.length())
        assertEquals("site-0.example", result.dnsRules.getJSONObject(0).getJSONArray("domain").getString(0))
        assertEquals("word-254", result.dnsRules.getJSONObject(1018).getJSONArray("domain_keyword").getString(0))
        assertEquals("local", result.dnsRules.getJSONObject(1019).getString("server"))
        assertFalse(result.dnsRules.getJSONObject(1019).has("domain"))
        assertEquals("direct", result.routeRules.getJSONObject(1019).getString("outbound"))
    }

    @Test
    fun `one more domain predicate exceeds route limit before dns compilation`() {
        val error = assertFailsWith<IllegalArgumentException> { compile(expandedPolicy(lastFields = 4)) }
        assertEquals("Routing groups expand beyond the Linux policy router rule limit", error.message)
    }

    @Test
    fun `probe consumes a rule in both route and dns expansions`() {
        val accepted = compile(expandedPolicy(lastFields = 2), probe = listOf("probe.example"))
        assertEquals(1020, accepted.routeRules.length())
        assertEquals(1020, accepted.dnsRules.length())
        assertEquals("probe.example", accepted.routeRules.getJSONObject(1018).getJSONArray("domain").getString(0))
        assertEquals("vpn", accepted.routeRules.getJSONObject(1018).getString("outbound"))
        assertEquals("probe.example", accepted.dnsRules.getJSONObject(1018).getJSONArray("domain").getString(0))
        assertEquals("fake", accepted.dnsRules.getJSONObject(1018).getString("server"))
        assertEquals("local", accepted.dnsRules.getJSONObject(1019).getString("server"))
        val error = assertFailsWith<IllegalArgumentException> {
            compile(expandedPolicy(lastFields = 3), probe = listOf("probe.example"))
        }
        assertEquals("Routing groups expand beyond the Linux policy router rule limit", error.message)
    }

    @Test
    fun `conflicting domain policies retain priority in routes and dns when reordered`() {
        val block = group("blocked", RoutingGroupAction.Block)
        val direct = group("direct", RoutingGroupAction.Direct)
        for ((groups, routeTargets, dnsServers) in listOf(
            Triple(listOf(block, direct), listOf("block", "direct"), listOf("fake", "local")),
            Triple(listOf(direct, block), listOf("direct", "block"), listOf("local", "fake")),
        )) {
            val result = compile(RoutingConfig(groups = groups, privateDirect = false))
            assertEquals(3, result.routeRules.length())
            assertEquals(3, result.dnsRules.length())
            for (index in groups.indices) {
                val route = result.routeRules.getJSONObject(index)
                val dns = result.dnsRules.getJSONObject(index)
                assertEquals("shared.example", route.getJSONArray("domain").getString(0))
                assertEquals("shared.example", dns.getJSONArray("domain").getString(0))
                assertEquals(routeTargets[index], route.getString("outbound"))
                assertEquals(dnsServers[index], dns.getString("server"))
            }
            assertEquals("vpn", result.routeRules.getJSONObject(2).getString("outbound"))
            assertEquals("fake", result.dnsRules.getJSONObject(2).getString("server"))
        }
    }

    private fun group(id: String, action: RoutingGroupAction) = RoutingGroup(
        id, id, true, action, RoutingGroupSources(domains = listOf("shared.example")),
    )

    private fun expandedPolicy(lastFields: Int): RoutingConfig {
        val groups = List(255) { index ->
            val fields = if (index == 254) lastFields else 4
            RoutingGroup(
                "group-$index", "Group $index", true, RoutingGroupAction.Direct,
                RoutingGroupSources(
                    domains = listOf("site-$index.example"),
                    domainSuffixes = listOf("suffix-$index.example"),
                    domainKeywords = if (fields >= 3) listOf("word-$index") else emptyList(),
                    domainRegexes = if (fields >= 4) listOf("regex-$index") else emptyList(),
                ),
            )
        }
        return RoutingConfig(groups = groups, finalAction = RoutingGroupAction.Direct, privateDirect = false)
    }

    private fun compile(config: RoutingConfig, probe: List<String> = emptyList()) =
        RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = RoutingEngineOutbound("vpn"),
            fakeipServerTag = "fake",
            directDnsServerTag = "local",
            probeHosts = probe,
            android = true,
        )
}
