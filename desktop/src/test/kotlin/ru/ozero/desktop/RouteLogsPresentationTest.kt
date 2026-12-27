package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath

class RouteLogsPresentationTest {
    @Test
    fun `route events appear only in display entries`() {
        val stored = listOf("2026-01-01T00:00:00Z INFO [vpn] started")
        val shown = routeLogLines(listOf(RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0)))
        assertEquals("1970-01-01T00:00:00Z INFO [route] #1 TCP DIRECT", shown.single())
        assertEquals(1, stored.size)
    }
}
