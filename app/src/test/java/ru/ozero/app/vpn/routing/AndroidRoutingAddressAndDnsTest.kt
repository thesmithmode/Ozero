package ru.ozero.app.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.splittunnel.RoutingImportError
import ru.ozero.app.ui.splittunnel.RoutingImportResult
import ru.ozero.app.ui.splittunnel.parseAndroidRoutingImport
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.singboxconfig.ConfigBuilder
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AndroidRoutingAddressAndDnsTest {
    @Test
    fun `Android import rejects IPv4 prefixes with empty signed or nonnumeric octets`() {
        val json = JSONObject(RoutingConfigCodec.toJson(ipPolicy(listOf("192.0.2.0/24"))))
        val sources = json.getJSONArray("groups").getJSONObject(0).getJSONObject("sources")
        for (selector in listOf("192..2.3/24", "192.-1.2.3/24", "192.a.2.3/24")) {
            sources.put("ipCidrs", JSONArray().put(selector))
            assertEquals(
                RoutingImportResult.Rejected(RoutingImportError.INVALID),
                parseAndroidRoutingImport(json.toString(), 35),
                selector,
            )
        }
    }

    @Test
    fun `Android import preserves canonical IPv6 with a longer later zero run and single zeros`() {
        val prefixes = listOf("2001:0:0:4::7/128", "2001:db8:0:1:2:3:4:5/128")
        val policy = ipPolicy(prefixes)
        val imported = assertIs<RoutingImportResult.Accepted>(
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(policy), 35),
        )
        assertEquals(prefixes, imported.config.groups.single().sources.ipCidrs)
        val rules = config(imported.config).getJSONObject("route").getJSONArray("rules").items()
        val selector = rules.single { it.optJSONArray("ip_cidr")?.optString(0) == prefixes.first() }
        assertEquals(prefixes, (0 until 2).map { selector.getJSONArray("ip_cidr").getString(it) })
    }

    @Test
    fun `a domain-only AND rule preserves both matches before selecting direct DNS`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    id = "domain-only",
                    name = "Domain",
                    enabled = true,
                    action = RoutingGroupAction.Direct,
                    sources = RoutingGroupSources(
                        domains = listOf("exact.example.org"),
                        domainSuffixes = listOf("example.org"),
                    ),
                    dnsMode = RoutingDnsMode.DIRECT,
                    matchAll = true,
                ),
            ),
            privateDirect = false,
        )
        val root = config(policy)
        val dnsRules = root.getJSONObject("dns").getJSONArray("rules").items()
        val matched = dnsRules.single { it.optString("server") == "ozero-direct-dns" }
        assertEquals("logical", matched.getString("type"))
        assertEquals("and", matched.getString("mode"))
        val conditions = matched.getJSONArray("rules").items()
        assertEquals(2, conditions.size)
        assertEquals("exact.example.org", conditions.single { it.has("domain") }.getJSONArray("domain").getString(0))
        assertEquals(
            "example.org",
            conditions.single { it.has("domain_suffix") }.getJSONArray("domain_suffix").getString(0),
        )
        assertEquals("ozero-fakeip", dnsRules.last().getString("server"))
    }

    private fun config(policy: RoutingConfig): JSONObject = JSONObject(
        applyAndroidRouting(
            ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList()),
            policy,
            RoutingRuleSetFiles.None,
            ipv6Enabled = true,
        ),
    )

    private fun ipPolicy(prefixes: List<String>) = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "net", "Networks", true, RoutingGroupAction.Block,
                RoutingGroupSources(ipCidrs = prefixes),
            ),
        ),
        privateDirect = false,
    )

    private fun JSONArray.items(): List<JSONObject> = (0 until length()).map(::getJSONObject)
}
