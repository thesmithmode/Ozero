package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

class SingboxPolicyMixedTargetsTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `active bridge keeps protected DNS when default route blocks`() = withRoutingHost("Linux") {
        val bridge = DesktopPolicyTunBridgeTarget(
            engineId = "warp",
            interfaceName = "ozeroWarp1",
            upstreamHosts = listOf("warp.example"),
            parentHelperLeaseId = "parent-lease",
            supportsIpv6 = false,
        )
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, emptyList()),
            bridge,
        )
        val parsed = SingboxPolicyTunConfig.parse(config, bridge)
        val dns = JSONObject(config).getJSONObject("dns")
        assertEquals(SingboxPolicyTunConfig.RESOLVE_DNS_TAG, dns.getString("final"))
        assertFalse(parsed.ipv6Enabled)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `secondary bridge routes retain protected DNS and only used target capabilities`() = withRoutingHost("Linux") {
        val proxy = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("singbox", 24010, mutableListOf()) {
            override val supportsIpv6 = true
        }
        for (bridgeIpv6 in listOf(false, true)) {
            val bridge = DesktopPolicyTunBridgeTarget(
                engineId = "warp",
                interfaceName = "ozeroWarp1",
                upstreamHosts = listOf("warp.example"),
                parentHelperLeaseId = "parent-lease",
                supportsIpv6 = bridgeIpv6,
            )
            val rule = DesktopRoutingRule(
                id = "warp-rule", priority = 10, enabled = true, domains = listOf("example.org"),
                action = DesktopRoutingAction.ENGINE, engineId = "warp",
            )
            val targets = listOf(proxy, bridge)
            val unusedJson = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), proxy, targets,
            )
            val unused = SingboxPolicyTunConfig.parse(unusedJson, proxy, targets)
            assertEquals(listOf("singbox.example"), unused.upstreamHosts)
            assertTrue(unused.permittedEgressInterfaces.isEmpty())
            assertNull(unused.parentHelperLeaseId)
            assertTrue(unused.ipv6Enabled)

            val json = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(rule)), proxy, targets,
            )
            val root = JSONObject(json)
            val parsed = SingboxPolicyTunConfig.parse(json, proxy, targets)
            val dns = root.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
            assertEquals(SingboxPolicyTunConfig.RESOLVE_DNS_TAG, dns.getString("tag"))
            assertEquals("engine", dns.getString("detour"))
            assertFalse(dns.has("bind_interface"))
            assertEquals(listOf("singbox.example", "warp.example"), parsed.upstreamHosts)
            assertEquals(listOf("ozeroWarp1"), parsed.permittedEgressInterfaces)
            assertEquals("parent-lease", parsed.parentHelperLeaseId)
            assertEquals(bridgeIpv6, parsed.ipv6Enabled)
            assertTrue(parsed.upstreamIpv6Enabled)
            assertEquals(if (bridgeIpv6) 2 else 1, parsed.addresses.size)

            val ipv4Json = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(rule)),
                proxy,
                targets,
                ipv6Enabled = false,
            )
            val ipv4Config = SingboxPolicyTunConfig.parse(ipv4Json, proxy, targets, ipv6Enabled = false)
            assertFalse(ipv4Config.ipv6Enabled)
            assertFalse(ipv4Config.upstreamIpv6Enabled)
        }
    }
}
