package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig

class SingboxPolicyTunConfigCorruptionMatrixTest {
    private val bridge = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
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
            .put("username", "user")
            .put("password", "secret")
            .put("version", "5")
    }

    @Test
    fun `each SOCKS credential must match the selected session`() {
        val cases: List<JSONObject.() -> Unit> = listOf(
            { getJSONArray("outbounds").getJSONObject(0).remove("username") },
            { getJSONArray("outbounds").getJSONObject(0).put("password", "other") },
            { getJSONArray("outbounds").getJSONObject(0).put("version", "4") },
        )
        assertCorruptions(proxy, "The engine outbound authentication does not match the selected proxy session.", cases)
    }

    @Test
    fun `DNS server structure and protected binding reject isolated corruption`() {
        val invalidLists: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").put("servers", JSONArray()) },
            { getJSONObject("dns").getJSONArray("servers").put(JSONObject()).put(JSONObject()) },
        )
        assertCorruptions(bridge, "The policy DNS server list is invalid.", invalidLists)

        val invalidEntry: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").getJSONArray("servers").put(0, "invalid") },
        )
        assertCorruptions(bridge, "The policy DNS server is invalid.", invalidEntry)

        val wrongBinding: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("bind_interface", "eth0") },
            {
                getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                    .apply {
                        remove("bind_interface")
                        put("detour", "engine")
                    }
            },
        )
        assertCorruptions(
            bridge,
            "Real-DNS resolution must use the active protected engine, never physical direct egress.",
            wrongBinding,
        )
    }

    @Test
    fun `DNS tags cannot be duplicated or substituted`() {
        val duplicateReal: List<JSONObject.() -> Unit> = listOf(
            {
                val servers = getJSONObject("dns").getJSONArray("servers")
                servers.put(JSONObject(servers.getJSONObject(1).toString()))
            },
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("tag", "unknown") },
        )
        assertCorruptions(bridge, "The policy configuration requires a protected real-DNS resolver.", duplicateReal)

        val duplicateFake: List<JSONObject.() -> Unit> = listOf(
            {
                val servers = getJSONObject("dns").getJSONArray("servers")
                servers.put(JSONObject(servers.getJSONObject(0).toString()))
            },
        )
        assertCorruptions(bridge, "The policy DNS server tags must be unique.", duplicateFake)

        val missingFake: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(0).put("tag", "unknown") },
        )
        assertCorruptions(bridge, "The policy FakeIP resolver is invalid.", missingFake)
    }

    @Test
    fun `proxy DNS cannot bind to a physical interface or another outbound`() {
        val invalid: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("detour", "direct") },
            {
                getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                    .apply {
                        remove("detour")
                        put("bind_interface", "eth0")
                    }
            },
        )
        assertCorruptions(
            proxy,
            "Real-DNS resolution must use the active protected engine, never physical direct egress.",
            invalid,
        )
    }

    @Test
    fun `legacy protected DNS requires exact address port and dial settings`() {
        val invalid: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server", "dns.example") },
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server_port", 53.5) },
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("type", "tcp") },
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("extra", true) },
            { getJSONObject("dns").put("final", "ozero-fakeip") },
        )
        assertCorruptions(proxy, "The policy DNS resolver configuration is invalid.", invalid)
    }

    @Test
    fun `fake DNS rejects missing fields and alternate types`() {
        val invalid: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(0).remove("inet6_range") },
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(0).put("type", "udp") },
            { getJSONObject("dns").getJSONArray("servers").getJSONObject(0).put("extra", true) },
        )
        assertCorruptions(bridge, "The policy FakeIP resolver is invalid.", invalid)
    }

    @Test
    fun `DNS interception requires exact prefix with and without sniffing`() {
        for (target in listOf(bridge, proxy)) {
            val invalid: List<JSONObject.() -> Unit> = listOf(
                {
                    val rules = getJSONObject("route").getJSONArray("rules")
                    val offset = if (rules.getJSONObject(0).optString("action") == "sniff") 1 else 0
                    rules.getJSONObject(offset).put("protocol", JSONArray().put("tls"))
                },
                {
                    val rules = getJSONObject("route").getJSONArray("rules")
                    val offset = if (rules.getJSONObject(0).optString("action") == "sniff") 1 else 0
                    rules.getJSONObject(offset + 1).put("port", JSONArray().put("53"))
                },
                {
                    val rules = getJSONObject("route").getJSONArray("rules")
                    val offset = if (rules.getJSONObject(0).optString("action") == "sniff") 1 else 0
                    rules.getJSONObject(offset + 1).put("extra", true)
                },
            )
            assertCorruptions(target, "Policy DNS interception must precede all routing rules.", invalid)
        }
    }

    @Test
    fun `routing rejects malformed and unknown outbound references before admission`() {
        val invalid: List<Pair<String, JSONObject.() -> Unit>> = listOf(
            corruption("sing-box final route references an unknown outbound.") {
                getJSONObject("route").put("final", "missing")
            },
            corruption("sing-box route rule outbound must be a string.") {
                getJSONObject("route").getJSONArray("rules").put(
                    JSONObject().put("action", "route").put("outbound", 7),
                )
            },
            corruption("sing-box route rule references an unknown outbound.") {
                getJSONObject("route").getJSONArray("rules").put(
                    JSONObject().put("action", "route").put("outbound", "missing"),
                )
            },
            corruption("sing-box route rules must be objects.") {
                getJSONObject("route").getJSONArray("rules").put("invalid")
            },
        )
        for ((reason, change) in invalid) {
            assertCorruptions(bridge, reason, listOf(change))
        }
    }

    private fun corruption(reason: String, change: JSONObject.() -> Unit): Pair<String, JSONObject.() -> Unit> =
        reason to change

    private fun assertCorruptions(
        target: DesktopPolicyTunOutboundTarget,
        reason: String,
        changes: List<JSONObject.() -> Unit>,
    ) {
        val source = SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target)
        SingboxPolicyTunConfig.parse(source, target)
        val baseline = JSONObject(source)
        assertEquals("engine", baseline.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        val servers = baseline.getJSONObject("dns").getJSONArray("servers")
        assertEquals(2, servers.length())
        assertEquals(SingboxPolicyTunConfig.FAKEIP_DNS_TAG, servers.getJSONObject(0).getString("tag"))
        val realTag = if (target.isBridge) {
            SingboxPolicyTunConfig.RESOLVE_DNS_TAG
        } else {
            SingboxPolicyTunConfig.ENGINE_DNS_TAG
        }
        assertEquals(realTag, servers.getJSONObject(1).getString("tag"))
        for (change in changes) {
            val config = JSONObject(source).apply(change)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), target)
            }
            assertEquals(reason, failure.message)
        }
    }
}
