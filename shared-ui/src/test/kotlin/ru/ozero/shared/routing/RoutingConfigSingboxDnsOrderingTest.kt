package ru.ozero.shared.routing

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class RoutingConfigSingboxDnsOrderingTest {
    private fun compile(
        config: RoutingConfig,
        directAllowed: Boolean = true,
        active: RoutingEngineOutbound = RoutingEngineOutbound("engine"),
        probe: List<String> = emptyList(),
    ) =
        RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = active,
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            resolveServerTag = "resolve",
            directAllowed = directAllowed,
            probeHosts = probe,
        )

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    @Test
    fun `kill switch suppresses explicitly requested direct DNS on an engine group`() {
        val group = RoutingGroup(
            "tunnel",
            "Tunnel",
            true,
            RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("edge.example")),
            RoutingDnsMode.DIRECT,
        )
        val config = RoutingConfig(listOf(group), privateDirect = false)
        assertTrue(compile(config).usesDirectDns)
        val restricted = compile(config, directAllowed = false)
        assertFalse(restricted.usesDirectDns)
        assertEquals("fake", restricted.dnsRules.objects().single().getString("server"))
        assertEquals("engine", restricted.routeRules.getJSONObject(0).getString("outbound"))
    }

    @Test
    fun `Android preserves compound user rules before private and probe routes`() {
        val disabled = RoutingGroup(
            "disabled", "Disabled", false, RoutingGroupAction.Block,
            RoutingGroupSources(processPaths = listOf("/unsupported")),
        )
        val compound = RoutingGroup(
            "compound", "Compound", true, RoutingGroupAction.Block,
            RoutingGroupSources(
                domains = listOf("probe.example"), ports = listOf(443), portRanges = listOf("8000:9000"),
            ),
            matchAll = true,
        )
        val later = RoutingGroup(
            "later", "Later", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("later.example")),
        )
        val result = RoutingConfigSingboxCompiler.compile(
            RoutingConfig(listOf(disabled, compound, later), RoutingGroupAction.Direct, privateDirect = true),
            RoutingEngineOutbound("engine"), fakeipServerTag = "fake", directDnsServerTag = "direct-dns",
            probeHosts = listOf("probe.example"), android = true,
        )
        val routes = result.routeRules.objects()
        assertEquals(
            listOf("block", "direct", "direct", "engine", "direct"), routes.map { it.getString("outbound") },
        )
        assertEquals("and", routes[0].getString("mode"))
        val conditions = routes[0].getJSONArray("rules").objects()
        assertEquals(2, conditions.size)
        assertEquals(listOf("probe.example"), conditions[0].getJSONArray("domain").toList())
        assertEquals(listOf(443), conditions[1].getJSONArray("port").toList())
        assertEquals(listOf("8000:9000"), conditions[1].getJSONArray("port_range").toList())
        assertEquals(listOf("later.example"), routes[1].getJSONArray("domain").toList())
        assertTrue(routes[2].getBoolean("ip_is_private"))
        assertEquals(listOf("probe.example"), routes[3].getJSONArray("domain").toList())
        assertFalse(routes[4].has("domain"))
        assertEquals(listOf("fake"), result.dnsRules.objects().map { it.getString("server") })
        assertFalse(result.usesDirectDns)
    }

    @Test
    fun `only the connectivity probe uses the bridge with a direct default`() {
        val bridge = RoutingEngineOutbound("engine", isBridge = true)
        val config = RoutingConfig(finalAction = RoutingGroupAction.Direct, privateDirect = false)
        val out = compile(config, active = bridge, probe = listOf("probe.example"))
        val rules = out.routeRules.objects()
        assertEquals(listOf("resolve", "route", "route"), rules.map { it.getString("action") })
        assertEquals("resolve", rules.first().getString("server"))
        assertEquals(listOf("engine"), rules[1].getJSONArray("preferred_by").toList())
        assertEquals("direct", rules.last().getString("outbound"))
        assertEquals(listOf("fake", "direct-dns"), out.dnsRules.objects().map { it.getString("server") })
        assertFalse(out.finalIsBridge)

        for (invalid in listOf(null, "", "bad tag")) {
            assertThrows(IllegalArgumentException::class.java) {
                RoutingConfigSingboxCompiler.compile(
                    config,
                    bridge,
                    fakeipServerTag = "fake",
                    directDnsServerTag = "direct",
                    resolveServerTag = invalid,
                    probeHosts = listOf("probe.example"),
                )
            }
        }
    }

    @Test
    fun `probe exceptions follow all user rules and never override a blocked final action`() {
        val groups = listOf(
            RoutingGroup(
                "domain", "Domain", true, RoutingGroupAction.Block,
                RoutingGroupSources(domains = listOf("probe.example")),
            ),
            RoutingGroup(
                "process", "Process", true, RoutingGroupAction.Block,
                RoutingGroupSources(processPaths = listOf("/usr/bin/python3")),
            ),
            RoutingGroup(
                "ip", "IP", true, RoutingGroupAction.Block,
                RoutingGroupSources(ipCidrs = listOf("203.0.113.0/24")),
            ),
        )
        val direct = compile(
            RoutingConfig(groups, RoutingGroupAction.Direct, privateDirect = false),
            probe = listOf("probe.example"),
        )
        val routes = direct.routeRules.objects()
        assertEquals(
            listOf("resolve", "route", "route", "route", "route", "route"),
            routes.map { it.getString("action") },
        )
        assertEquals(
            listOf("block", "block", "block", "engine", "direct"),
            routes.drop(1).map { it.getString("outbound") },
        )
        assertTrue(routes[1].getJSONArray("domain").toList().contains("probe.example"))
        assertTrue(routes[4].getJSONArray("domain").toList().contains("probe.example"))
        assertEquals("fake", direct.dnsRules.objects().first().getString("server"))

        for (finalAction in listOf(RoutingGroupAction.Block, RoutingGroupAction.Auto)) {
            val compiled = compile(
                RoutingConfig(emptyList(), finalAction, privateDirect = false),
                probe = listOf("probe.example"),
            )
            assertTrue(compiled.routeRules.objects().none { it.has("domain") })
            assertTrue(compiled.dnsRules.objects().none { it.has("domain") })
        }
    }

    @Test
    fun `blocked final action keeps ordered domain rules for routes and DNS`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "blocked", "Blocked", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("probe.example")),
                ),
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("other.example")),
                ),
            ),
            finalAction = RoutingGroupAction.Block,
            privateDirect = false,
        )
        val compiled = compile(config, probe = listOf("probe.example"))
        val routes = compiled.routeRules.objects()
        val dns = compiled.dnsRules.objects()

        assertEquals(listOf("block", "direct", "block"), routes.map { it.getString("outbound") })
        assertEquals(listOf("fake", "direct-dns", "fake"), dns.map { it.getString("server") })
        assertEquals(listOf("probe.example"), routes[0].getJSONArray("domain").toList())
        assertEquals(listOf("other.example"), routes[1].getJSONArray("domain").toList())
        assertEquals(listOf("probe.example"), dns[0].getJSONArray("domain").toList())
        assertEquals(listOf("other.example"), dns[1].getJSONArray("domain").toList())
        assertFalse(routes.last().has("domain"))
        assertFalse(dns.last().has("domain"))
    }

    @Test
    fun `port constraints prevent later direct DNS while OR domains remain decidable`() {
        val mixed = RoutingGroup(
            "mixed", "Mixed", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("mixed.example"), ports = listOf(443)),
        )
        val later = RoutingGroup(
            "later", "Later", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("later.example")),
        )
        for (matchAll in listOf(false, true)) {
            val result = compile(
                RoutingConfig(listOf(mixed.copy(matchAll = matchAll), later), RoutingGroupAction.Direct, false),
            )
            val dns = result.dnsRules.objects()
            assertEquals(!matchAll, result.usesDirectDns)
            assertEquals(
                if (matchAll) listOf("fake") else listOf("direct-dns", "fake"),
                dns.map { it.getString("server") },
            )
            if (!matchAll) assertEquals(listOf("mixed.example"), dns.first().getJSONArray("domain").toList())
            assertTrue(dns.none { it.optJSONArray("domain")?.toList()?.contains("later.example") == true })
        }
    }

    @Test
    fun `explicit tunnel DNS precedes later direct domains and respects direct prohibition`() {
        val tunnel = RoutingGroup(
            "tunnel", "Tunnel", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("tunnel.example")),
            dnsMode = RoutingDnsMode.TUNNEL,
        )
        val direct = RoutingGroup(
            "direct", "Direct", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("direct.example")),
        )
        val config = RoutingConfig(listOf(tunnel, direct), RoutingGroupAction.Block, false)
        val allowed = compile(config).dnsRules.objects()
        assertEquals(listOf("resolve", "direct-dns", "fake"), allowed.map { it.getString("server") })
        assertEquals(listOf("tunnel.example"), allowed[0].getJSONArray("domain").toList())
        assertEquals(listOf("direct.example"), allowed[1].getJSONArray("domain").toList())
        assertThrows(IllegalArgumentException::class.java) { compile(config, directAllowed = false) }
    }
}
