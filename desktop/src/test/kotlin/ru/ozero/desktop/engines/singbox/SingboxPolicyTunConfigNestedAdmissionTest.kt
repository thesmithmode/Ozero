package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.shared.routingui.RoutingConfig

class SingboxPolicyTunConfigNestedAdmissionTest {
    private val target = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))

    @Test
    fun `nested mixed rule sets require protected resolution before routing`() {
        val proxy = object : DesktopPolicyTunOutboundTarget by target {
            override val isBridge = false
            override val interfaceName: String? = null
            override val host = "127.0.0.1"
            override val port = 24001
            override fun outboundJson() = JSONObject()
                .put("type", "socks")
                .put("tag", "engine")
                .put("server", host)
                .put("server_port", port)
        }
        val source = SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), proxy)
        val mixed = JSONObject()
            .put("type", "logical")
            .put("mode", "and")
            .put(
                "rules",
                JSONArray()
                    .put(JSONObject().put("rule_set", JSONArray().put("rs-geosite-example")))
                    .put(
                        JSONObject().put("type", "logical").put("mode", "or").put(
                            "rules",
                            JSONArray().put(JSONObject().put("rule_set", JSONArray().put("rs-geoip-example"))),
                        ),
                    ),
            )
            .put("action", "route")
            .put("outbound", "engine")

        val unsafe = JSONObject(source)
        unsafe.getJSONObject("route").getJSONArray("rules").put(mixed)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(unsafe.toString(), proxy)
        }
        assertEquals("IP policy routes require protected DNS resolution.", failure.message)

        val safe = JSONObject(source)
        val route = safe.getJSONObject("route")
        val original = route.getJSONArray("rules")
        val rules = JSONArray()
        for (index in 0 until original.length()) {
            val rule = original.getJSONObject(index)
            if (rule.optString("action") == "route" && rules.length() == index) {
                rules.put(JSONObject().put("action", "resolve").put("server", SingboxPolicyTunConfig.ENGINE_DNS_TAG))
                rules.put(mixed)
            }
            rules.put(rule)
        }
        route.put("rules", rules)
        assertEquals(1, (0 until rules.length()).count { rules.getJSONObject(it).optString("action") == "resolve" })
        SingboxPolicyTunConfig.parse(safe.toString(), proxy)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows rejects deeply nested direct DNS and excessive nesting`() {
        val previous = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")
            val source = SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target)
            val direct = JSONObject().put("server", SingboxPolicyTunConfig.DIRECT_DNS_TAG)
            var deep: Any = JSONObject().put("server", SingboxPolicyTunConfig.ENGINE_DNS_TAG)
            repeat(40) { deep = JSONArray().put(deep) }
            for (extra in listOf(direct, deep)) {
                val config = JSONObject(source)
                config.getJSONObject("dns").put("nested", extra)
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.parse(config.toString(), target)
                }
                assertEquals(
                    "Direct DNS is unavailable on Windows while the full-tunnel kill switch is active.",
                    failure.message,
                )
            }
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows rejects a routed Telegram target without a WARP bridge`() {
        val previous = System.getProperty("os.name")
        val telegram = object : DesktopPolicyTunOutboundTarget {
            override val engineId = "tgwss"
            override val upstreamHosts = listOf("149.154.175.50")
            override val isBridge = false
            override val interfaceName: String? = null
            override val host = "127.0.0.1"
            override val port = 24010
            override val parentHelperLeaseId: String? = null
            override fun outboundJson() = JSONObject()
                .put("type", "socks")
                .put("tag", "engine")
                .put("server", host)
                .put("server_port", port)
        }
        try {
            System.setProperty("os.name", "Linux")
            val source = SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), telegram)
            val parsed = SingboxPolicyTunConfig.parse(source, telegram)
            assertTrue(parsed.warpTelegramRoutes.isEmpty())
            System.setProperty("os.name", "Windows 11")
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(source, telegram)
            }
            assertEquals("Windows TGWSS routing requires a live WARP bridge target.", failure.message)
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }
}
