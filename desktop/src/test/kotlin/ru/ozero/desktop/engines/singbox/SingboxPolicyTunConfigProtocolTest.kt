package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class SingboxPolicyTunConfigProtocolTest {
    private val bridge = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
    private val proxy = object : DesktopPolicyTunOutboundTarget by bridge {
        override val engineId = "masque"
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24001
        override val supportsIpv6 = false
        override fun outboundJson() = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }

    @Test
    fun `protocol selectors require sniffing on bridge routes including logical groups`() {
        for (target in listOf(bridge, proxy)) {
            for (protocol in listOf(false, true)) {
                for (matchAll in listOf(false, true)) {
                    val group = RoutingGroup(
                        "selected",
                        "Selected",
                        true,
                        RoutingGroupAction.Auto,
                        RoutingGroupSources(
                            domains = listOf("example.org"),
                            protocols = if (protocol) listOf("tls") else emptyList(),
                        ),
                        matchAll = matchAll,
                    )
                    val source = SingboxPolicyTunConfig.build(
                        RoutingConfig(groups = listOf(group), privateDirect = false),
                        target,
                    )
                    val rules = JSONObject(source).getJSONObject("route").getJSONArray("rules")
                    val sniff = rules.getJSONObject(0).optString("action") == "sniff"
                    assertEquals(!target.isBridge || protocol, sniff)
                    val routeRules = (0 until rules.length()).map { rules.getJSONObject(it) }
                    if (protocol && matchAll) {
                        val logical = routeRules.single { it.optString("type") == "logical" }
                        assertTrue(logical.getJSONArray("rules").length() >= 2)
                    }
                    val parsed = SingboxPolicyTunConfig.parse(source, target)
                    assertEquals(target.upstreamHosts, parsed.upstreamHosts)
                    assertEquals(target.supportsIpv6, parsed.ipv6Enabled)
                }
            }
        }
    }

    @Test
    fun `both builders reject a bridge without a protected DNS interface`() {
        val missingInterface = object : DesktopPolicyTunOutboundTarget by bridge {
            override val interfaceName: String? = null
        }
        val builds = listOf<() -> String>(
            { SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), missingInterface) },
            {
                SingboxPolicyTunConfig.build(
                    DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                    missingInterface,
                )
            },
        )
        builds.forEach { build ->
            val failure = assertThrows(IllegalArgumentException::class.java) { build() }
            assertEquals("The active bridge must provide its protected DNS interface.", failure.message)
        }
    }
}
