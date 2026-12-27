package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RouteLogsTest {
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
