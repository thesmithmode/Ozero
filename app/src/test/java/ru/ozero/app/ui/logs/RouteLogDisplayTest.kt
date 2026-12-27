package ru.ozero.app.ui.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.logging.LogLevel
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath

class RouteLogDisplayTest {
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
}
