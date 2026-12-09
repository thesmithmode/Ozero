package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunConfigAdmissionTest {
    @Test
    fun `builder rejects incomplete or ambiguous live target sets`() {
        val active = socks("opera")
        val other = socks("masque")

        assertThrows(IllegalArgumentException::class.java) {
            build(active, listOf(other))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(active, listOf(active, socks("opera")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(active, listOf(active) + (1..16).map { socks("engine-$it") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(socks("empty", upstreamHosts = emptyList()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(active, dnsServerAddress = "01.1.1.1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(socks("incompatible", outboundType = "direct"))
        }
    }

    @Test
    fun `parser rejects outbound references outside the validated tag set`() {
        val target = socks("opera")
        val source = JSONObject(build(target))

        val unknownDetour = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").getJSONObject(1).put("detour", "missing")
        }
        val nonStringDetour = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").getJSONObject(1).put("detour", 7)
        }
        val unknownSelector = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").put(
                JSONObject().put("type", "selector").put("tag", "extra-selector")
                    .put("outbounds", JSONArray().put("missing")),
            )
        }
        val nonStringSelector = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").put(
                JSONObject().put("type", "selector").put("tag", "extra-selector")
                    .put("outbounds", JSONArray().put(7)),
            )
        }
        val unknownRoute = JSONObject(source.toString()).apply {
            getJSONObject("route").getJSONArray("rules").getJSONObject(0).put("outbound", "missing")
        }

        listOf(unknownDetour, nonStringDetour, unknownSelector, nonStringSelector, unknownRoute).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(invalid.toString(), target)
            }
        }
    }

    @Test
    fun `parser enforces source size bound before JSON interpretation`() {
        val oversized = " ".repeat(SingboxPolicyTunConfig.MAX_CONFIG_BYTES + 1)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(oversized, socks("opera"))
        }

        assertTrue(failure.message.orEmpty().contains("size limit"))
    }

    private fun build(
        active: DesktopPolicyTunOutboundTarget,
        available: List<DesktopPolicyTunOutboundTarget> = listOf(active),
        dnsServerAddress: String = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
    ) = SingboxPolicyTunConfig.build(
        policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
        activeTarget = active,
        availableTargets = available,
        dnsServerAddress = dnsServerAddress,
    )

    private fun socks(
        id: String,
        upstreamHosts: List<String> = listOf("$id.example"),
        outboundType: String = "socks",
    ): DesktopPolicyTunOutboundTarget = object : DesktopPolicyTunOutboundTarget {
        override val engineId = id
        override val upstreamHosts = upstreamHosts
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24000
        override val parentHelperLeaseId: String? = null

        override fun outboundJson() = JSONObject()
            .put("type", outboundType)
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }
}
