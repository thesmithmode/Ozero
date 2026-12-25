package ru.ozero.app.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routing.SingboxPolicyDnsRules
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidBridgePolicyTest {
    @Test
    fun `DNS query guards reject scalar types even when the other fields are valid`() {
        for (index in 0..1) {
            val rules = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "protected")
            val guard = rules.getJSONObject(index)
            guard.put("query_type", guard.getJSONArray("query_type").get(0))
            assertFailsWith<IllegalArgumentException> {
                SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "protected")
            }
        }
    }

    @Test
    fun `application selectors require an identifiable vpn session`() {
        val group = RoutingGroup(
            "apps", "Apps", true, RoutingGroupAction.Block,
            RoutingGroupSources(processNames = listOf("org.example.app")),
        )
        val config = RoutingConfig(groups = listOf(group))
        validateAndroidRouting(config, proxyMode = false, sdk = 29)
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(config, proxyMode = false, sdk = 28) }
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(config, proxyMode = true, sdk = 35) }
    }

    @Test
    fun `foreign engine actions are rejected before startup`() {
        val config = RoutingConfig(finalAction = RoutingGroupAction.engine("SINGBOX"))
        assertFailsWith<IllegalArgumentException> { validateAndroidRouting(config, proxyMode = false, sdk = 35) }
    }

    @Test
    fun `proxy bridge rejects unmatched traffic when final action blocks`() {
        val input = """
            {
              "route": {},
              "dns": {"servers": [{"type": "local", "tag": "dns-local"}], "final": "dns-local"},
              "outbounds": [{"type": "socks", "tag": "proxy", "server": "127.0.0.1"},
                            {"type": "direct", "tag": "direct"}]
            }
        """.trimIndent()
        val result = JSONObject(
            applyAndroidRouting(
                input,
                RoutingConfig(finalAction = RoutingGroupAction.Block, dnsProvider = DnsProvider.QUAD9),
                RoutingRuleSetFiles.None,
                ipv6Enabled = false,
                proxyMode = true,
            ),
        )
        val route = result.getJSONObject("route")
        val rules = route.getJSONArray("rules")
        assertEquals("proxy", route.getString("final"))
        assertEquals("reject", rules.getJSONObject(rules.length() - 1).getString("action"))
        assertTrue((0 until rules.length()).any { rules.getJSONObject(it).optString("action") == "resolve" })
        val servers = result.getJSONObject("dns").getJSONArray("servers")
        val tunnel = (0 until servers.length()).map(servers::getJSONObject)
            .first { it.optString("tag") == "ozero-tunnel-dns" }
        assertEquals("proxy", tunnel.getString("detour"))
        val dnsRules = result.getJSONObject("dns").getJSONArray("rules")
        assertEquals("AAAA", dnsRules.getJSONObject(0).getString("query_type"))
        SingboxPolicyDnsRules.requireQueryTypeGuards(dnsRules, "ozero-tunnel-dns", offset = 1)
    }
}
