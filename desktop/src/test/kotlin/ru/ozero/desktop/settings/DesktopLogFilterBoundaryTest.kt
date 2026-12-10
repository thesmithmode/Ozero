package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopLogFilterBoundaryTest {
    @Test
    fun `parser accepts an empty message and sanitizes control characters before parsing`() {
        val noMessage = DesktopLogFilter.parse("instant INFO [component]")
        val sanitized = DesktopLogFilter.parse("instant ERROR [component] failed\nnext")

        assertEquals("", noMessage?.message)
        assertEquals("failed next", sanitized?.message)
        assertEquals("instant ERROR [component] failed next", sanitized?.source)
    }

    @Test
    fun `parser rejects malformed levels and component delimiters`() {
        listOf(
            "instant DEBUG [component] message",
            "instant INFO [] message",
            "instant WARN [component]message",
            " INFO [component] message",
            "instant ERROR component message",
        ).forEach { assertNull(DesktopLogFilter.parse(it), it) }
    }

    @Test
    fun `unknown threshold leaves entries unfiltered while component remains exact`() {
        val lines = listOf(
            "instant INFO [one] info",
            "instant WARN [one] warning",
            "instant ERROR [two] error",
            "unstructured input",
        )

        assertEquals(2, DesktopLogFilter.filter(lines, "one", "DEBUG").size)
        assertEquals(listOf("Все", "one", "two"), DesktopLogFilter.components(lines))
        assertEquals(listOf(DesktopLogFilter.ALL), DesktopLogFilter.components(listOf("invalid")))
        assertEquals(emptyList<DesktopLogEntry>(), DesktopLogFilter.filter(lines, "missing", "INFO"))
    }
}
