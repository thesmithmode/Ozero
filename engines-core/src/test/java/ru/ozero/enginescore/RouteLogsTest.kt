package ru.ozero.enginescore

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RouteLogsTest {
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
    fun `wire conversion accepts only typed nonsensitive fields`() {
        val event = RouteLogEvent(3, RouteNetwork.UDP, RoutePath.PROXY, 123)
        assertEquals(event, decodeRouteLogEvent(encodeRouteLogEvent(event)))
        val typed = event.copy(outbound = RouteOutbound.HYSTERIA2)
        assertEquals(typed, decodeRouteLogEvent(encodeRouteLogEvent(typed)))
        assertEquals(null, decodeRouteLogEvent("3|UDP|secret.example|123"))
    }
}
