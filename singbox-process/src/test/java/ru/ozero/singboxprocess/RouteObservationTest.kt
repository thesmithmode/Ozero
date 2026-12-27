package ru.ozero.singboxprocess

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath

class RouteObservationTest {
    @Test
    fun `traffic tracking adds no controller listener and preserves config`() {
        val config = enableRouteObservation("""{"outbounds":[{"type":"direct","tag":"direct"}]}""")
        val root = JSONObject(config)
        assertEquals("direct", root.getJSONArray("outbounds").getJSONObject(0).getString("type"))
        assertFalse(root.getJSONObject("experimental").getJSONObject("clash_api").has("external_controller"))
    }

    @Test
    fun `invalid experimental section stays invalid for native validation`() {
        val config = """{"outbounds":[],"experimental":"invalid"}"""
        assertEquals(config, enableRouteObservation(config))
    }

    @Test
    fun `only known network and outbound types produce events`() {
        assertEquals(RouteNetwork.TCP to RoutePath.DIRECT, classifyRoute("tcp", "direct"))
        assertEquals(RouteNetwork.UDP to RoutePath.PROXY, classifyRoute("udp", "hysteria2"))
        // Tracker chain contains groups, not outbound detours.
        assertEquals(RouteNetwork.TCP to RoutePath.PROXY, classifyRoute("tcp", "vless"))
        assertNull(classifyRoute("raw", "direct"))
        assertNull(classifyRoute("tcp", "unknown"))
    }
}
