package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routingui.RoutingPresets

class SingboxPolicyIpv4DnsTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `IPv4 policy suppresses AAAA before any DNS route in both builders`() = withRoutingHost("Linux") {
        val target = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("singbox", 24010, mutableListOf()) {
            override val supportsIpv6 = true
        }
        val configs = listOf(
            SingboxPolicyTunConfig.build(RoutingPresets.russia(), target, ipv6Enabled = false),
            SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                target,
                ipv6Enabled = false,
            ),
        )
        for (config in configs) {
            SingboxPolicyTunConfig.parse(config, target, ipv6Enabled = false)
            val root = JSONObject(config)
            val dns = root.getJSONObject("dns")
            assertEquals("ipv4_only", dns.getString("strategy"))
            val first = dns.getJSONArray("rules").getJSONObject(0)
            assertEquals("AAAA", first.getJSONArray("query_type").getString(0))
            assertEquals("predefined", first.getString("action"))
            assertEquals("NOERROR", first.getString("rcode"))
            dns.remove("strategy")
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(root.toString(), target, ipv6Enabled = false)
            }
            dns.put("strategy", "ipv4_only")
            first.put("action", "route")
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(root.toString(), target, ipv6Enabled = false)
            }
        }
        val dualStack = JSONObject(
            SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), target,
            ),
        )
        assertFalse(dualStack.getJSONObject("dns").has("strategy"))
    }
}
