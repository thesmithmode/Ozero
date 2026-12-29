package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RouteLogsTest {
    @Test
    fun `cutoff clear does not invalidate later pending attempt`() {
        val buffer = RouteLogBuffer(clock = { 30L })
        val route = SingboxRoutes("""{"outbounds":[{"tag":"direct","type":"direct"}]}""")
            .resolve("direct", "direct")!!
        val generation = buffer.generation()
        buffer.clearBefore(20L)
        buffer.recordIfCurrent(RouteNetwork.TCP, route, generation)
        assertEquals(listOf(1L), buffer.events.value.map { it.sequence })
    }

    @Test
    fun `buffer rejects nonpositive capacity`() {
        listOf(0, -1).forEach { capacity ->
            assertThrows(IllegalArgumentException::class.java) { RouteLogBuffer(capacity) }
        }
    }

    @Test
    fun `clearing the view retains session sequence`() {
        val buffer = RouteLogBuffer()
        buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        buffer.clear()
        assertEquals(emptyList<RouteLogEvent>(), buffer.events.value)
        buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        assertEquals(2L, buffer.events.value.single().sequence)
    }

    @Test
    fun `delayed clear removes only routes recorded before cutoff`() {
        var now = 10L
        val buffer = RouteLogBuffer(clock = { now })
        buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        now = 30L
        buffer.record(RouteNetwork.UDP, RoutePath.PROXY)
        buffer.clearBefore(20L)
        assertEquals(listOf(2L), buffer.events.value.map { it.sequence })
    }

    @Test
    fun `clear preserves routes with the same clock reading as the cutoff`() {
        val buffer = RouteLogBuffer(clock = { 20L })
        buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        buffer.clearBefore(20L)
        assertEquals(listOf(1L), buffer.events.value.map { it.sequence })
    }

    @Test
    fun `recorded route retains network path and outbound`() {
        val buffer = RouteLogBuffer()
        buffer.record(RouteNetwork.UDP, RoutePath.PROXY, RouteOutbound.HYSTERIA2)
        val event = buffer.events.value.single()
        assertEquals(RouteNetwork.UDP, event.network)
        assertEquals(RoutePath.PROXY, event.path)
        assertEquals(RouteOutbound.HYSTERIA2, event.outbound)
        assertEquals("#1 UDP PROXY HYSTERIA2", formatRouteLogEvent(event))
    }

    @Test
    fun `bounded session buffer keeps only latest events and resets sequence`() {
        val buffer = RouteLogBuffer(2)
        buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        buffer.record(RouteNetwork.UDP, RoutePath.PROXY)
        buffer.record(RouteNetwork.TCP, RoutePath.CHAIN)
        assertEquals(listOf(2L, 3L), buffer.events.value.map { it.sequence })
        assertEquals(listOf(RoutePath.PROXY, RoutePath.CHAIN), buffer.events.value.map { it.path })
        buffer.reset()
        assertEquals(emptyList<RouteLogEvent>(), buffer.events.value)
        buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        assertEquals(1L, buffer.events.value.single().sequence)
    }
}

class RouteLogWireTest {
    @Test
    fun `chain retains only typed hops in the bounded buffer and wire format`() {
        val buffer = RouteLogBuffer()
        val catalog = SingboxRoutes(
            """{"outbounds":[
                {"tag":"private","type":"vless","detour":"internal"},
                {"tag":"internal","type":"socks","server":"secret.example"}
            ]}""",
        )
        val route = checkNotNull(catalog.resolve("private", "vless"))
        buffer.record(RouteNetwork.TCP, route)
        val event = buffer.events.value.single()
        assertEquals("#1 TCP CHAIN VLESS → SOCKS", formatRouteLogEvent(event))
        val wire = encodeRouteLogEvent(event)
        assertEquals("1|TCP|CHAIN|${event.timestampMs}|VLESS>SOCKS", wire)
        assertEquals(event, decodeRouteLogEvent(wire))
        assertNull(decodeRouteLogEvent("1|TCP|CHAIN|0|VLESS>secret.example"))
        assertNull(decodeRouteLogEvent("1|TCP|DIRECT|0|VLESS>SOCKS"))
    }

    @Test
    fun `ambiguous route fields and control characters disable observation`() {
        val entries = listOf(
            """{"type":"vless","tag":"private","Detour":"missing"}""",
            """{"type":"vless","tag":"private","TAG":"other"}""",
            """{"type":"vless","tag":"private\ninbound"}""",
            """{"type":"vless","tag":"private"},{"type":"direct","tag":"private"}""",
        )
        entries.forEach { entriesJson ->
            val catalog = SingboxRoutes("""{"outbounds":[$entriesJson]}""")
            assertEquals(false, catalog.canObserve)
            assertNull(catalog.resolve("private", "vless"))
        }
    }

    @Test
    fun `resolved suffixes never bypass the hop bound`() {
        val outbounds = (1..16).joinToString(",") { index ->
            """{"tag":"$index","type":"socks","detour":"${index - 1}"}"""
        }
        val catalog = SingboxRoutes("""{"outbounds":[{"type":"direct","tag":"0"},$outbounds]}""")
        assertEquals(RoutePath.CHAIN, catalog.resolve("15", "socks")?.path)
        assertNull(catalog.resolve("16", "socks"))
    }

    @Test
    fun `unresolved detours and conflicting outbound observations cannot identify a route`() {
        val catalog = SingboxRoutes(
            """{"outbounds":[
                {"tag":"loop","type":"vless","detour":"loop"},
                {"tag":"broken","type":"socks","detour":"missing"},
                {"tag":"dynamic","type":"vless","detour":"group"},
                {"tag":"group","type":"selector","outbounds":["direct"]},
                {"tag":"direct","type":"direct"}
            ]}""",
        )
        assertNull(catalog.resolve("loop", "vless"))
        assertNull(catalog.resolve("broken", "socks"))
        assertNull(catalog.resolve("dynamic", "vless"))
        assertNull(catalog.resolve("group", "selector"))
        assertNull(catalog.resolve("direct", "socks"))
        assertNull(catalog.resolve("missing", "direct"))
        assertEquals(RoutePath.DIRECT, catalog.resolve("direct", "DIRECT")?.path)
    }

    @Test
    fun `display format contains only typed route fields`() {
        val event = RouteLogEvent(3, RouteNetwork.UDP, RoutePath.PROXY, 123, RouteOutbound.HYSTERIA2)
        assertEquals("#3 UDP PROXY HYSTERIA2", formatRouteLogEvent(event))
        assertEquals("#3 UDP PROXY", formatRouteLogEvent(event.copy(outbound = null)))
    }

    @Test
    fun `wire conversion accepts only typed nonsensitive fields`() {
        val event = RouteLogEvent(3, RouteNetwork.UDP, RoutePath.PROXY, 123)
        assertEquals(event, decodeRouteLogEvent(encodeRouteLogEvent(event)))
        val typed = event.copy(outbound = RouteOutbound.HYSTERIA2)
        assertEquals(typed, decodeRouteLogEvent(encodeRouteLogEvent(typed)))
        assertEquals(null, decodeRouteLogEvent("3|UDP|secret.example|123"))
    }

    @Test
    fun `all supported route types survive wire conversion`() {
        for (network in RouteNetwork.entries) {
            for (path in RoutePath.entries) {
                for (outbound in RouteOutbound.entries) {
                    val event = RouteLogEvent(1, network, path, 0, outbound)
                    assertEquals(event, decodeRouteLogEvent(encodeRouteLogEvent(event)))
                }
            }
        }
    }

    @Test
    fun `wire conversion rejects invalid fields and additional data`() {
        val invalid = listOf(
            "0|TCP|DIRECT|0|DIRECT",
            "-1|TCP|DIRECT|0|DIRECT",
            "sequence|TCP|DIRECT|0|DIRECT",
            "1|ICMP|DIRECT|0|DIRECT",
            "1|TCP|secret.example|0|DIRECT",
            "1|TCP|DIRECT|-1|DIRECT",
            "1|TCP|DIRECT|time|DIRECT",
            "1|TCP|DIRECT|0|secret.example",
            "1|TCP|DIRECT|0|DIRECT|secret.example",
        )
        invalid.forEach { assertNull(decodeRouteLogEvent(it), it) }
        assertEquals(
            RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0, RouteOutbound.DIRECT),
            decodeRouteLogEvent("1|TCP|DIRECT|0|DIRECT"),
        )
    }
}
