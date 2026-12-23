package ru.ozero.shared.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class RoutingConfigSingboxDnsOrderingTest {
    private fun compile(config: RoutingConfig, directAllowed: Boolean = true) =
        RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = RoutingEngineOutbound("engine"),
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            resolveServerTag = "resolve",
            directAllowed = directAllowed,
        )

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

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
