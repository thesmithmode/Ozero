package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingConfig

class SingboxPolicyTunConfigReferencesTest {
    private val target = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))

    @Test
    fun `reserved outbound references reject malformed and unknown tags`() {
        val cases = listOf(
            Triple("detour", 7, "sing-box outbound detour must be a string."),
            Triple("detour", "missing", "sing-box outbound detour references an unknown outbound."),
            Triple("outbounds", JSONArray().put(7), "sing-box selector entries must be strings."),
            Triple("outbounds", JSONArray().put("missing"), "sing-box selector references an unknown outbound."),
        )
        for ((key, value, reason) in cases) {
            val config = source()
            config.getJSONArray("outbounds").getJSONObject(2).put(key, value)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), target)
            }
            assertEquals(reason, failure.message)
        }
    }

    @Test
    fun `missing and empty route rules cannot bypass DNS interception`() {
        for (missing in listOf(true, false)) {
            val config = source()
            val route = config.getJSONObject("route")
            if (missing) route.remove("rules") else route.put("rules", JSONArray())
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(config.toString(), target)
            }
            val reason = if (missing) {
                "Policy DNS interception rules are required."
            } else {
                "Policy DNS interception must precede all routing rules."
            }
            assertEquals(reason, failure.message)
        }
    }

    @Test
    fun `domain rule sets do not require IP resolution`() {
        for (tag in listOf("rs-geosite-example", "rs-karing-geosite-example")) {
            val config = source()
            config.getJSONObject("route").getJSONArray("rules").put(
                JSONObject().put("action", "route").put("outbound", "engine")
                    .put("rules", JSONArray().put(JSONObject().put("rule_set", JSONArray().put(tag)))),
            )
            SingboxPolicyTunConfig.parse(config.toString(), target)
        }
    }

    private fun source(): JSONObject =
        JSONObject(SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target))
}
