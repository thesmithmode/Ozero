package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopLogFilterTest {
    @Test
    fun `components are distinct sorted and include all filter`() {
        val lines = listOf(
            "2026-11-30T07:00:00Z INFO [WARP] connected",
            "2026-11-30T07:00:01Z WARN [Desktop] retrying",
            "2026-11-30T07:00:02Z ERROR [WARP] failed",
        )

        assertEquals(listOf("Все", "Desktop", "WARP"), DesktopLogFilter.components(lines))
    }

    @Test
    fun `filters by component and keeps entries at or above minimum severity`() {
        val lines = listOf(
            "2026-11-30T07:00:00Z INFO [WARP] connected",
            "2026-11-30T07:00:01Z WARN [Desktop] retrying",
            "2026-11-30T07:00:02Z ERROR [WARP] failed",
            "not a structured desktop log line",
        )

        assertEquals(
            listOf("ERROR"),
            DesktopLogFilter.filter(lines, "WARP", "WARN").map { it.level.name },
        )
        assertEquals(
            listOf("WARN", "ERROR"),
            DesktopLogFilter.filter(lines, DesktopLogFilter.ALL, "WARN").map { it.level.name },
        )
    }

    @Test
    fun `parses component and message without altering sanitized source`() {
        val entry = DesktopLogFilter.parse("2026-11-30T07:00:00Z ERROR [WARP] token=<redacted>")

        assertEquals("WARP", entry?.component)
        assertEquals("token=<redacted>", entry?.message)
        assertEquals("2026-11-30T07:00:00Z ERROR [WARP] token=<redacted>", entry?.source)
        assertNull(DesktopLogFilter.parse("malformed"))
    }

    @Test
    fun `log levels have Russian display labels without changing source names`() {
        assertEquals("Информация", DesktopLogFilter.levelFilterLabel("INFO"))
        assertEquals("Предупреждение", DesktopLogFilter.levelFilterLabel("WARN"))
        assertEquals("Ошибка", DesktopLogFilter.levelFilterLabel("ERROR"))
        assertEquals("DEBUG", DesktopLogFilter.levelFilterLabel("DEBUG"))

        val source = "2026-11-30T07:00:00Z ERROR [WARP] failed"
        assertEquals(source, DesktopLogFilter.parse(source)?.source)
    }
}
