package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig

class SingboxPolicyTunConfigScalarAdmissionTest {
    private val target = object : DesktopPolicyTunOutboundTarget {
        override val engineId = "proxy"
        override val upstreamHosts = listOf("192.0.2.1")
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24001
        override val parentHelperLeaseId: String? = null
        override fun outboundJson() = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }

    @Test
    fun `scalar and array IP sets require resolution even inside logical rules`() {
        for (tag in listOf("rs-geoip-example", "remote-example", "unknown")) {
            for (value in listOf<Any>(tag, JSONArray().put(tag))) {
                for (nested in listOf(false, true)) {
                    assertSetRequiresResolution(value, nested)
                }
            }
        }
    }

    private fun assertSetRequiresResolution(value: Any, nested: Boolean) {
        val config = source()
        val matcher = JSONObject().put("rule_set", value)
        val route = if (nested) {
            JSONObject().put("type", "logical").put("mode", "and")
                .put("rules", JSONArray().put(matcher).put(JSONObject().put("port", JSONArray().put(443))))
        } else {
            matcher
        }
        insertBeforeRoute(config, route.put("action", "route").put("outbound", "direct"))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(config.toString(), target)
        }
        assertEquals("IP policy routes require protected DNS resolution.", failure.message)
    }

    @Test
    fun `protected resolution admits scalar IP sets and domain sets remain usable`() {
        for (tag in listOf("rs-geoip-example", "rs-geosite-example", "rs-karing-geosite-example")) {
            val config = source()
            val outbound = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                "engine"
            } else {
                "direct"
            }
            insertBeforeRoute(
                config,
                JSONObject().put("action", "resolve").put("server", SingboxPolicyTunConfig.ENGINE_DNS_TAG),
                JSONObject().put("rule_set", tag).put("action", "route").put("outbound", outbound),
            )
            SingboxPolicyTunConfig.parse(config.toString(), target)
        }
        for (tag in listOf("rs-geosite-example", "rs-karing-geosite-example")) {
            val config = source()
            insertBeforeRoute(
                config,
                JSONObject().put("rule_set", tag).put("action", "route").put("outbound", "engine"),
            )
            SingboxPolicyTunConfig.parse(config.toString(), target)
        }
    }

    @Test
    fun `unsupported actions cannot modify destinations or bypass routing`() {
        for (action in listOf("route-options", "bypass", "reject", "sniff", "hijack-dns", "")) {
            val config = source()
            insertBeforeRoute(config, JSONObject().put("action", action).put("override_address", "192.0.2.2"))
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), target)
            }
            assertEquals("Policy route action is invalid.", failure.message)
        }
    }

    @Test
    fun `unknown and mixed rule sets cannot bypass protected resolution`() {
        val sets = listOf(
            JSONObject.NULL,
            42,
            JSONArray().put("rs-geosite-example").put("remote-example"),
            JSONArray().put("rs-geosite-example").put(JSONObject.NULL),
            JSONArray().put("rs-geosite-example").put(42),
        )
        for (value in sets) {
            assertSetRequiresResolution(value, nested = false)
            assertSetRequiresResolution(value, nested = true)
        }
    }

    @Test
    fun `resolution after routing or with matchers is rejected`() {
        val invalidResolves = listOf(
            JSONObject().put("action", "resolve").put("server", SingboxPolicyTunConfig.ENGINE_DNS_TAG)
                .put("domain", "example.org"),
            JSONObject().put("action", "resolve").put("server", "direct-dns"),
        )
        for (resolve in invalidResolves) {
            val config = source()
            insertBeforeRoute(config, resolve)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), target)
            }
            assertEquals(
                "Policy route resolution must use the protected DNS resolver before routing.",
                failure.message,
            )
        }
        val config = source()
        config.getJSONObject("route").getJSONArray("rules").put(
            JSONObject().put("action", "resolve").put("server", SingboxPolicyTunConfig.ENGINE_DNS_TAG),
        )
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(config.toString(), target)
        }
        assertEquals(
            "Policy route resolution must use the protected DNS resolver before routing.",
            failure.message,
        )
    }

    private fun source(): JSONObject =
        JSONObject(SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target))

    private fun insertBeforeRoute(config: JSONObject, vararg additions: JSONObject) {
        val route = config.getJSONObject("route")
        val original = route.getJSONArray("rules")
        val updated = JSONArray()
        var inserted = false
        for (index in 0 until original.length()) {
            val rule = original.getJSONObject(index)
            if (!inserted && rule.optString("action") == "route") {
                additions.forEach { updated.put(it) }
                inserted = true
            }
            updated.put(rule)
        }
        check(inserted)
        route.put("rules", updated)
    }
}
