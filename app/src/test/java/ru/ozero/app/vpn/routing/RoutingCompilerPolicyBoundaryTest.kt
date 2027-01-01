package ru.ozero.app.vpn.routing

import org.json.JSONArray
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RoutingCompilerPolicyBoundaryTest {
    @Test
    fun `probe cannot make forbidden direct group or final action valid`() {
        val directGroup = RoutingGroup(
            "direct", "Direct", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("probe.example")),
        )
        val configs = listOf(
            RoutingConfig(groups = listOf(directGroup), privateDirect = false),
            RoutingConfig(finalAction = RoutingGroupAction.Direct, privateDirect = false),
        )
        for (config in configs) {
            val error = assertFailsWith<IllegalArgumentException> {
                RoutingConfigSingboxCompiler.compile(
                    config, RoutingEngineOutbound("engine"),
                    fakeipServerTag = "fake", directDnsServerTag = "direct-dns",
                    probeHosts = listOf("probe.example"), directAllowed = false,
                )
            }
            assertEquals(RoutingConfigSingboxCompiler.DIRECT_UNAVAILABLE, error.message)
        }
    }

    @Test
    fun `restricted direct dns and private routes stay suppressed alongside protected dns and probe`() {
        val groups = listOf(
            RoutingGroup(
                "protected", "Protected", true, RoutingGroupAction.Auto,
                RoutingGroupSources(domains = listOf("protected.example")), RoutingDnsMode.TUNNEL,
            ),
            RoutingGroup(
                "requested", "Requested", true, RoutingGroupAction.Block,
                RoutingGroupSources(domains = listOf("requested.example")), RoutingDnsMode.DIRECT,
            ),
        )
        val result = RoutingConfigSingboxCompiler.compile(
            RoutingConfig(groups, RoutingGroupAction.Auto, privateDirect = true),
            RoutingEngineOutbound("engine"),
            fakeipServerTag = "fake", directDnsServerTag = "direct-dns", resolveServerTag = "protected-dns",
            probeHosts = listOf("probe.example"), directAllowed = false,
        )
        assertFalse(result.usesDirectDns)
        assertEquals(3, result.routeRules.length())
        assertEquals("engine", result.routeRules.getJSONObject(0).getString("outbound"))
        assertEquals("block", result.routeRules.getJSONObject(1).getString("outbound"))
        assertEquals("engine", result.routeRules.getJSONObject(2).getString("outbound"))
        assertPolicyDomains(result.routeRules)
        for (index in 0 until result.routeRules.length()) {
            assertFalse(result.routeRules.getJSONObject(index).has("ip_is_private"))
        }
        assertEquals(3, result.dnsRules.length())
        assertEquals("protected-dns", result.dnsRules.getJSONObject(0).getString("server"))
        assertEquals("fake", result.dnsRules.getJSONObject(1).getString("server"))
        assertEquals("fake", result.dnsRules.getJSONObject(2).getString("server"))
        assertPolicyDomains(result.dnsRules)
    }

    private fun assertPolicyDomains(rules: JSONArray) {
        listOf("protected.example", "requested.example").forEachIndexed { index, domain ->
            val domains = rules.getJSONObject(index).getJSONArray("domain")
            assertEquals(1, domains.length())
            assertEquals(domain, domains.getString(0))
        }
        assertFalse(rules.getJSONObject(2).has("domain"))
    }
}
