package ru.ozero.app.ui.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath

class RouteLogDisplayTest {
    @Test
    fun `clear prevents an in flight poll from restoring old events`() {
        val state = RouteEventSnapshots()
        val oldEvent = RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0)
        val oldGeneration = state.generation
        state.update(oldGeneration, listOf(oldEvent))
        state.beginClear(20L)
        assertEquals(emptyList<RouteLogEvent>(), state.events.value)
        state.update(oldGeneration, listOf(oldEvent))
        state.update(state.generation, listOf(oldEvent))
        assertEquals(emptyList<RouteLogEvent>(), state.events.value)
        val duringClear = state.generation
        state.finishClear(20L)
        state.update(oldGeneration, listOf(oldEvent))
        state.update(duringClear, listOf(oldEvent))
        assertEquals(emptyList<RouteLogEvent>(), state.events.value)
        val newEvent = RouteLogEvent(2, RouteNetwork.UDP, RoutePath.PROXY, 1)
        state.update(state.generation, listOf(newEvent))
        assertEquals(listOf(newEvent), state.events.value)
    }

    @Test
    fun `chain appears in the route filter only when an event exists`() {
        val original = LogsUiState(tagFilter = "route")
        val event = RouteLogEvent(
            1, RouteNetwork.TCP, RoutePath.CHAIN, 0, RouteOutbound.VLESS, listOf(RouteOutbound.SOCKS),
        )
        assertEquals(0, original.withRouteEvents(emptyList()).filteredEntries.size)
        val displayed = original.withRouteEvents(listOf(event))
        assertEquals("#1 TCP CHAIN VLESS → SOCKS", displayed.filteredEntries.single().message)
    }

    @Test
    fun `route events are added to displayed entries and respect existing filter`() {
        val original = LogsUiState(levelFilter = "INFO")
        val displayed = original.withRouteEvents(listOf(RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 123)))
        assertEquals(0, original.entries.size)
        assertEquals(LogLevel.INFO, displayed.filteredEntries.single().level)
        assertEquals("#1 TCP DIRECT", displayed.filteredEntries.single().message)
        assertEquals(0, displayed.copy(levelFilter = "WARN").filteredEntries.size)
        assertEquals(0, displayed.copy(tagFilter = "vpn").filteredEntries.size)
        assertEquals(1, displayed.copy(tagFilter = "route").filteredEntries.size)
    }

    @Test
    fun `expired route filter restores regular entries without resetting the minimum level`() {
        val message = LogEntry(0L, LogLevel.ERROR, "vpn", 1, "disconnected")
        val filtered = LogsUiState(entries = listOf(message), tagFilter = "route", levelFilter = "ERROR")
        assertEquals(emptyList<LogEntry>(), filtered.withRouteEvents(comparisonRouteEvents).filteredEntries)
        val restored = filtered.withRouteEvents(emptyList())
        assertEquals(FILTER_ALL, restored.tagFilter)
        assertEquals("ERROR", restored.levelFilter)
        assertEquals(listOf(message), restored.filteredEntries)
    }
}
