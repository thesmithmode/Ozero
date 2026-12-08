package ru.ozero.desktop.settings

import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopLogTimestampFormatterTest {
    @Test
    fun `formats UTC timestamps in the requested local timezone`() {
        assertEquals(
            "2026-12-06 17:00:00",
            DesktopLogTimestampFormatter.format("2026-12-06T14:00:00Z", ZoneId.of("Europe/Moscow")),
        )
    }

    @Test
    fun `keeps unparseable timestamps visible`() {
        assertEquals("timestamp-unavailable", DesktopLogTimestampFormatter.format("timestamp-unavailable"))
    }
}
