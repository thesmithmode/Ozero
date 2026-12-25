package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.AvailableRoutingRuleSetFiles
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routingui.RoutingPresets

class SingboxPolicyIpv4DnsTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `generated dual stack profile can be restricted without altering its source`() = withRoutingHost("Linux") {
        val target = DesktopPolicyRuntimeTestTarget("singbox", 24010, mutableListOf())
        val generated = JSONObject(
            SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                target,
                ipv6Enabled = true,
            ),
        )
        // A policy TUN belongs to Ozero's outer runtime, not to an imported local proxy.
        // Preserve the builder's DNS/route rules while adapting this fixture to the single ingress.
        val inbounds = generated.getJSONArray("inbounds")
        val socks = JSONObject().put("type", "socks").put("listen", "127.0.0.1").put("listen_port", 1080).apply {
            (inbounds.getJSONObject(0).opt("tag") as? String)?.let { put("tag", it) }
        }
        val duplicateIngress = JSONObject(generated.toString()).apply {
            getJSONArray("inbounds").put(socks)
        }
        assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.parse(duplicateIngress.toString()) }
        generated.put("inbounds", JSONArray().put(socks))
        val source = generated.toString()
        val profile = SingboxDesktopProfile.parse(source)
        val runtime = JSONObject(profile.runtimeJson(false))
        assertEquals("ipv4_only", runtime.getJSONObject("dns").getString("strategy"))
        val firstRoute = runtime.getJSONObject("route").getJSONArray("rules").getJSONObject(0)
        assertEquals("::/0", firstRoute.getJSONArray("ip_cidr").getString(0))
        assertEquals("reject", firstRoute.getString("action"))
        assertEquals(source, profile.sourceJson)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `IPv4 policy suppresses AAAA before any DNS route in both builders`() = withRoutingHost("Linux") {
        val target = target()
        val builders = listOf<(Boolean) -> String>(
            { ipv6 ->
                SingboxPolicyTunConfig.build(
                    RoutingPresets.russia(),
                    target,
                    ipv6Enabled = ipv6,
                    ruleSetFiles = AvailableRoutingRuleSetFiles,
                )
            },
            { ipv6 ->
                SingboxPolicyTunConfig.build(
                    DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                    target,
                    ipv6Enabled = ipv6,
                )
            },
        )
        for (build in builders) {
            val config = build(false)
            SingboxPolicyTunConfig.parse(config, target, ipv6Enabled = false)
            val root = JSONObject(config)
            val dns = root.getJSONObject("dns")
            assertEquals("ipv4_only", dns.getString("strategy"))
            val rules = dns.getJSONArray("rules")
            val first = rules.getJSONObject(0)
            assertEquals(3, first.length())
            assertEquals(1, first.getJSONArray("query_type").length())
            assertEquals("AAAA", first.getJSONArray("query_type").getString(0))
            assertEquals("predefined", first.getString("action"))
            assertEquals("NOERROR", first.getString("rcode"))

            val dualStackDns = JSONObject(build(true)).getJSONObject("dns")
            assertFalse(dualStackDns.has("strategy"))
            val originalRules = dualStackDns.getJSONArray("rules")
            assertEquals(originalRules.length() + 1, rules.length())
            for (index in 0 until originalRules.length()) {
                assertTrue(originalRules.getJSONObject(index).similar(rules.getJSONObject(index + 1)))
            }
            assertInvalidGuards(config, target)
        }
    }

    private fun assertInvalidGuards(config: String, target: PolicyTunTarget) {
        val mutations = listOf<Pair<String, (JSONObject) -> Unit>>(
            "missing strategy" to { it.remove("strategy") },
            "wrong strategy" to { it.put("strategy", "prefer_ipv4") },
            "missing rules" to { it.remove("rules") },
            "wrong rules type" to { it.put("rules", "invalid") },
            "empty rules" to { it.put("rules", JSONArray()) },
            "wrong first rule" to { it.getJSONArray("rules").put(0, JSONObject().put("action", "route")) },
            "extra field" to { it.getJSONArray("rules").getJSONObject(0).put("domain", "example.org") },
            "wrong action" to { it.getJSONArray("rules").getJSONObject(0).put("action", "route") },
            "wrong rcode" to { it.getJSONArray("rules").getJSONObject(0).put("rcode", "NXDOMAIN") },
            "missing query types" to { it.getJSONArray("rules").getJSONObject(0).remove("query_type") },
            "wrong query type" to {
                it.getJSONArray("rules").getJSONObject(0).put("query_type", JSONArray().put("A"))
            },
            "multiple query types" to {
                it.getJSONArray("rules").getJSONObject(0).put("query_type", JSONArray().put("AAAA").put("A"))
            },
        )
        for ((name, mutate) in mutations) {
            val root = JSONObject(config)
            mutate(root.getJSONObject("dns"))
            val failure = assertThrows(
                IllegalArgumentException::class.java,
                { SingboxPolicyTunConfig.parse(root.toString(), target, ipv6Enabled = false) },
                name,
            )
            assertEquals("IPv6-disabled policy DNS must suppress AAAA queries.", failure.message, name)
        }
    }

    private fun target(): PolicyTunTarget =
        object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("singbox", 24010, mutableListOf()) {
            override val supportsIpv6 = true
        }
}
