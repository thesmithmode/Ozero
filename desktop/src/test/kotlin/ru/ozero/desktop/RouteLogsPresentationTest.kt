package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath

class RouteLogsPresentationTest {
    @Test
    fun `chain appears in the route filter only when an event exists`() {
        val event = RouteLogEvent(
            1, RouteNetwork.TCP, RoutePath.CHAIN, 0, RouteOutbound.VLESS, listOf(RouteOutbound.SOCKS),
        )
        assertEquals(0, routeLogLines(emptyList()).size)
        assertEquals(
            "1970-01-01T00:00:00Z INFO [route] #1 TCP CHAIN VLESS → SOCKS",
            routeLogLines(listOf(event)).single(),
        )
    }

    @Test
    fun `route events appear only in display entries`() {
        val stored = listOf("2026-01-01T00:00:00Z INFO [vpn] started")
        val shown = routeLogLines(listOf(RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0)))
        assertEquals("1970-01-01T00:00:00Z INFO [route] #1 TCP DIRECT", shown.single())
        assertEquals(1, stored.size)
    }
}
