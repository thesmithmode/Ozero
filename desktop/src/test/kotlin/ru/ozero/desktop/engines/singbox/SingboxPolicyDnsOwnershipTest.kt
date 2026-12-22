package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

class SingboxPolicyDnsOwnershipTest {
    @Test
    fun `active bridge remains protected when another engine owns the default route`() {
        val bridge = DesktopPolicyTunBridgeTarget(
            engineId = "warp",
            interfaceName = "ozeroWarp1",
            upstreamHosts = listOf("warp.example"),
            parentHelperLeaseId = "parent-lease",
            supportsIpv6 = false,
        )
        val proxy = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf()) {
            override val supportsIpv6 = true
        }
        val targets = listOf(bridge, proxy)
        val sources = listOf(
            SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList(), defaultEngineId = "masque"),
                bridge, targets,
            ),
            SingboxPolicyTunConfig.build(
                RoutingConfig(finalAction = RoutingGroupAction.engine("masque"), privateDirect = false),
                bridge, targets,
            ),
        )
        for (source in sources) {
            val parsed = SingboxPolicyTunConfig.parse(source, bridge, targets)
            val resolver = JSONObject(source).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
            assertEquals("ozeroWarp1", resolver.getString("bind_interface"))
            assertFalse(resolver.has("detour"))
            assertEquals(listOf("warp.example", "masque.example"), parsed.upstreamHosts)
            assertEquals(listOf("ozeroWarp1"), parsed.permittedEgressInterfaces)
            assertEquals("parent-lease", parsed.parentHelperLeaseId)
            assertFalse(parsed.ipv6Enabled)
            assertTrue(parsed.upstreamIpv6Enabled)
            assertEquals(1, parsed.addresses.size)
            val plan = SingboxPolicyTunRunner.policyRoutePlan(parsed, listOf("192.0.2.1/32"), true, false)
            assertEquals(listOf("ozeroWarp1"), plan.permittedEgressInterfaces)
            assertFalse(plan.tunnelRoutes.any { ':' in it })
            assertTrue("0.0.0.0/1" in plan.tunnelRoutes)
            assertTrue("128.0.0.0/1" in plan.tunnelRoutes)
            val tampered = JSONObject(source)
            tampered.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                .put("bind_interface", "physical0")
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(tampered.toString(), bridge, targets)
            }
        }
    }

    @Test
    fun `active proxy retains its bypass when the default route blocks traffic`() {
        val active = DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf())
        val source = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, emptyList()),
            active,
        )
        val parsed = SingboxPolicyTunConfig.parse(source, active)
        assertEquals(active.upstreamHosts, parsed.upstreamHosts)
        assertFalse(parsed.ipv6Enabled)
        assertEquals(
            "engine",
            JSONObject(source).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                .getString("detour"),
        )
    }
}
