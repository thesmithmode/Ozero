package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunConfigBridgeMutationTest {
    private val bridge = DesktopPolicyTunBridgeTarget(
        engineId = "warp",
        interfaceName = "ozeroWarp",
        upstreamHosts = listOf("192.0.2.1"),
        supportsIpv6 = false,
    )
    private val proxy = object : DesktopPolicyTunOutboundTarget {
        override val engineId = "masque"
        override val upstreamHosts = listOf("192.0.2.2")
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24001
        override val parentHelperLeaseId: String? = null
        override val supportsIpv6 = true
        override fun outboundJson() = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }

    @Test
    fun `selected and unused bridges preserve active DNS binding and IPv6 capability`() {
        val cases = listOf(
            Triple(proxy, bridge, proxy),
            Triple(proxy, bridge, bridge),
            Triple(bridge, proxy, bridge),
            Triple(bridge, proxy, proxy),
        )
        for ((active, other, selected) in cases) {
            for (requestedIpv6 in listOf(false, true)) {
                val targets = listOf(other, active)
                val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList(), selected.engineId)
                val source = SingboxPolicyTunConfig.build(policy, active, targets, requestedIpv6)
                val parsed = SingboxPolicyTunConfig.parse(source, active, targets, ipv6Enabled = requestedIpv6)
                val dns = JSONObject(source).getJSONObject("dns")
                val realTag = if (active.isBridge || selected.isBridge) {
                    SingboxPolicyTunConfig.RESOLVE_DNS_TAG
                } else {
                    SingboxPolicyTunConfig.ENGINE_DNS_TAG
                }
                val resolver = dns.getJSONArray("servers").getJSONObject(1)
                assertEquals(realTag, dns.getString("final"))
                assertEquals(realTag, resolver.getString("tag"))
                if (active.isBridge) {
                    assertEquals(bridge.interfaceName, resolver.getString("bind_interface"))
                } else {
                    assertEquals("engine", resolver.getString("detour"))
                }
                assertEquals(requestedIpv6 && !active.isBridge && !selected.isBridge, parsed.ipv6Enabled)
                assertEquals(selected.isBridge || active.isBridge, parsed.permittedEgressInterfaces.isNotEmpty())
            }
        }
    }

    @Test
    fun `unused bridge still requires its own bound outbound and reserved indexes`() {
        val targets = listOf(proxy, bridge)
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val source = SingboxPolicyTunConfig.build(policy, proxy, targets)
        val mutations: List<JSONObject.() -> Unit> = listOf(
            { getJSONArray("outbounds").remove(1) },
            { getJSONArray("outbounds").getJSONObject(1).put("interface", "eth0") },
            { getJSONArray("outbounds").getJSONObject(1).put("iproute2_table_index", 0) },
            { getJSONArray("outbounds").getJSONObject(1).put("iproute2_rule_index", "18000") },
            { getJSONArray("outbounds").getJSONObject(1).put("iproute2_rule_index", 18000.5) },
            { getJSONArray("outbounds").getJSONObject(1).put("iproute2_rule_index", 4_294_985_296L) },
            { getJSONArray("outbounds").getJSONObject(1).put("detour", "direct") },
        )
        SingboxPolicyTunConfig.parse(source, proxy, targets)
        for (mutate in mutations) {
            val config = JSONObject(source)
            config.mutate()
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), proxy, targets)
            }
        }
    }
}
