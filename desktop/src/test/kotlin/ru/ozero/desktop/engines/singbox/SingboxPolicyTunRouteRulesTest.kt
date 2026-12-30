package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxPolicyTunRouteRulesTest {
    @Test
    fun `bridge rule limit includes DNS interception and protocol sniffing`() {
        val routes = JSONArray()
        repeat(1_022) { index ->
            routes.put(
                JSONObject()
                    .put("domain", JSONArray().put("$index.example"))
                    .put("action", "route")
                    .put("outbound", "engine"),
            )
        }
        val rules = buildPolicyRouteRules(routes, usedBridge = true)
        assertEquals(1_024, rules.length())
        assertEquals("dns", rules.getJSONObject(0).getJSONArray("protocol").getString(0))
        assertEquals(53, rules.getJSONObject(1).getJSONArray("port").getInt(0))
        assertEquals("1021.example", rules.getJSONObject(1_023).getJSONArray("domain").getString(0))

        routes.getJSONObject(0).put("protocol", JSONArray().put("tls"))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            buildPolicyRouteRules(routes, usedBridge = true)
        }
        assertEquals("Routing groups expand beyond the Linux policy router rule limit", failure.message)
    }
}
