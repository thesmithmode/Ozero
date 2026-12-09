package ru.ozero.desktop.settings

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopLogTimestampFormatterTest {
    @Test
    fun `formats UTC timestamps in the requested local timezone`() {
        assertEquals(
            "2026-12-06 17:00:00",
            DesktopLogTimestampFormatter.format(
                "2026-12-06T14:00:00Z",
                ZoneId.of("Europe/Moscow"),
                Locale.US,
            ),
        )
    }

    @Test
    fun `formats profile update instants with the requested timezone and locale`() {
        assertEquals(
            "2026-12-06 17:00:00",
            DesktopLogTimestampFormatter.format(
                Instant.parse("2026-12-06T14:00:00Z"),
                ZoneId.of("Europe/Moscow"),
                Locale.US,
            ),
        )
    }

    @Test
    fun `keeps an extreme instant visible when local formatting is out of range`() {
        val timestamp = Instant.MAX

        assertEquals(
            timestamp.toString(),
            DesktopLogTimestampFormatter.format(timestamp, ZoneId.of("UTC"), Locale.US),
        )
    }

    @Test
    fun `keeps unparseable timestamps visible`() {
        assertEquals("timestamp-unavailable", DesktopLogTimestampFormatter.format("timestamp-unavailable"))
    }
}
