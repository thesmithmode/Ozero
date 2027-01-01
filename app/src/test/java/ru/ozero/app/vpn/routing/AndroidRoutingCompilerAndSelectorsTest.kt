package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AndroidRoutingCompilerAndSelectorsTest {
    @Test
    fun `AND groups combine ports in one predicate and keep a single domain predicate flat`() {
        fun compile(sources: RoutingGroupSources) = RoutingConfigSingboxCompiler.compile(
            RoutingConfig(
                groups = listOf(
                    RoutingGroup("group", "Group", true, RoutingGroupAction.Direct, sources, matchAll = true),
                ),
                finalAction = RoutingGroupAction.Auto,
                privateDirect = false,
            ),
            RoutingEngineOutbound("tunnel"),
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            android = true,
        )
        val mixed = compile(
            RoutingGroupSources(domains = listOf("example.org"), ports = listOf(443), portRanges = listOf("1000:2000")),
        )
        val route = mixed.routeRules.getJSONObject(0)
        assertEquals("and", route.getString("mode"))
        val predicates = route.getJSONArray("rules")
        assertEquals(2, predicates.length())
        assertEquals("example.org", predicates.getJSONObject(0).getJSONArray("domain").getString(0))
        assertEquals(443, predicates.getJSONObject(1).getJSONArray("port").getInt(0))
        assertEquals("1000:2000", predicates.getJSONObject(1).getJSONArray("port_range").getString(0))
        assertEquals("direct", route.getString("outbound"))
        assertEquals(1, mixed.dnsRules.length())
        assertEquals("fake", mixed.dnsRules.getJSONObject(0).getString("server"))
        assertFalse(mixed.usesDirectDns)

        val domain = compile(RoutingGroupSources(domains = listOf("example.org")))
        val domainRoute = domain.routeRules.getJSONObject(0)
        assertFalse(domainRoute.has("type"))
        assertEquals("example.org", domainRoute.getJSONArray("domain").getString(0))
        val dns = domain.dnsRules.getJSONObject(0)
        assertFalse(dns.has("type"))
        assertEquals("example.org", dns.getJSONArray("domain").getString(0))
        assertEquals("direct-dns", dns.getString("server"))
    }
}
