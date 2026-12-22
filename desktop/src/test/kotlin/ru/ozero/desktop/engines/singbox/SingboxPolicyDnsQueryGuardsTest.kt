package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routing.SingboxPolicyDnsRules

class SingboxPolicyDnsQueryGuardsTest {
    @Test
    fun `query guards precede unchanged split rules`() {
        val split = JSONObject().put("domain", JSONArray().put("example.org"))
            .put("action", "route").put("server", "direct-dns")
        val rules = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray().put(split), "engine-dns")
        SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "engine-dns")
        assertEquals(3, rules.length())
        assertEquals(65, rules.getJSONObject(0).getJSONArray("query_type").getInt(0))
        assertEquals(64, rules.getJSONObject(0).getJSONArray("query_type").getInt(1))
        assertEquals("NOERROR", rules.getJSONObject(0).getString("rcode"))
        assertTrue(rules.getJSONObject(1).getBoolean("invert"))
        assertEquals("engine-dns", rules.getJSONObject(1).getString("server"))
        assertTrue(split.similar(rules.getJSONObject(2)))
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "invalid tag")
        }
    }

    @Test
    fun `guards reject altered rules and respect IPv4 guard offset`() {
        val mutations = listOf<(JSONArray) -> Unit>(
            { it.getJSONObject(0).put("query_type", JSONArray().put("HTTPS").put("SVCB")) },
            { it.getJSONObject(0).put("domain", "example.org") },
            { it.getJSONObject(0).put("rcode", "NXDOMAIN") },
            { it.getJSONObject(1).put("invert", false) },
            { it.getJSONObject(1).put("server", "direct-dns") },
            { it.getJSONObject(1).put("query_type", JSONArray().put("A")) },
        )
        for (mutate in mutations) {
            val rules = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "engine-dns")
            mutate(rules)
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "engine-dns")
            }
        }
        val guarded = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "engine-dns")
        val ipv4 = JSONArray().put(JSONObject().put("query_type", JSONArray().put("AAAA")))
            .put(guarded.getJSONObject(0)).put(guarded.getJSONObject(1))
        SingboxPolicyDnsRules.requireQueryTypeGuards(ipv4, "engine-dns", 1)
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(ipv4, "engine-dns")
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `policy admission rejects altered query guards on Windows and Linux`() {
        val target = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("singbox", 24010, mutableListOf()) {
            override val supportsIpv6 = true
        }
        for (host in listOf("Windows 11", "Linux")) withRoutingHost(host) {
            for (ipv6 in listOf(true, false)) {
                val source = SingboxPolicyTunConfig.build(
                    DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                    target,
                    ipv6Enabled = ipv6,
                )
                SingboxPolicyTunConfig.parse(source, target, ipv6Enabled = ipv6)
                val root = JSONObject(source)
                val rules = root.getJSONObject("dns").getJSONArray("rules")
                rules.getJSONObject(if (ipv6) 1 else 2).put("server", "direct-dns")
                assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.parse(root.toString(), target, ipv6Enabled = ipv6)
                }
            }
        }
    }
}
