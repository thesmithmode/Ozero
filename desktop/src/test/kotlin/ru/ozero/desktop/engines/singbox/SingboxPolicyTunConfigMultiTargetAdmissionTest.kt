package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

internal class SingboxPolicyTunConfigMultiTargetAdmissionTest {
    private val bridge = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
    private val proxy =
        object : DesktopPolicyTunOutboundTarget by bridge {
            override val engineId = "singbox"
            override val isBridge = false
            override val interfaceName: String? = null
            override val host = "127.0.0.1"
            override val port = 24011

            override fun outboundJson() =
                JSONObject()
                    .put("type", "socks")
                    .put("tag", "engine")
                    .put("server", host)
                    .put("server_port", port)
        }

    @Test
    fun `a selected nonactive bridge preserves the active proxy DNS detour`() {
        val targets = listOf(proxy, bridge)
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList(), defaultEngineId = "warp")
        val config =
            RoutingConfig(
                groups =
                    listOf(
                        RoutingGroup(
                            "fixture",
                            "Fixture",
                            true,
                            RoutingGroupAction.engine("warp"),
                            RoutingGroupSources(domains = listOf("example.invalid")),
                        ),
                    ),
                privateDirect = false,
            )
        val sources =
            listOf(
                SingboxPolicyTunConfig.build(policy, proxy, targets),
                SingboxPolicyTunConfig.build(config, proxy, targets),
            )
        for (source in sources) {
            val dns = JSONObject(source).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
            assertEquals("engine", dns.getString("detour"))
            SingboxPolicyTunConfig.parse(source, proxy, targets)
        }
    }

    @Test
    fun `reserved outbound list cannot be incomplete even when another engine is present`() {
        val targets = listOf(proxy, bridge)
        val root = JSONObject(SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), proxy, targets))
        val original = root.getJSONArray("outbounds")
        val incomplete = JSONArray()
        for (i in 0 until original.length()) {
            val out = original.getJSONObject(i)
            if (out.getString("tag") != "block") incomplete.put(out)
        }
        root.put("outbounds", incomplete)
        assertEquals(
            "Policy outbounds must include engine, direct, and block.",
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(root.toString(), proxy, targets)
            }.message,
        )
    }

    @Test
    fun `malformed DNS metadata cannot leave an unclassified resolver`() {
        val source = SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), proxy)
        val missingRules = JSONObject(source)
        missingRules.getJSONObject("dns").remove("rules")
        assertEquals(
            "Policy DNS rules must be an array.",
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(missingRules.toString(), proxy)
            }.message,
        )
        val extra = JSONObject(source)
        extra.getJSONObject("dns").getJSONArray("servers").put(JSONObject().put("tag", "unused"))
        assertEquals(
            "The policy DNS server tags are invalid.",
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(extra.toString(), proxy)
            }.message,
        )
    }
}
