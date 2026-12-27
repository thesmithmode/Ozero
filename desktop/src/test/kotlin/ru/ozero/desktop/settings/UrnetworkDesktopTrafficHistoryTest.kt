package ru.ozero.desktop.settings

import java.nio.file.Path
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UrnetworkDesktopTrafficHistoryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `history records actual deltas across days and counter resets`() {
        val file = directory.resolve("traffic.properties")
        val firstDay = LocalDate.of(2026, 1, 1)
        UrnetworkDesktopTrafficHistory(file).record(100, firstDay)
        UrnetworkDesktopTrafficHistory(file).record(160, firstDay)
        UrnetworkDesktopTrafficHistory(file).record(160, firstDay.plusDays(1))
        val nextDay = UrnetworkDesktopTrafficHistory(file).load(firstDay.plusDays(1))
        assertEquals(firstDay.plusDays(1), nextDay.last().date)
        assertEquals(0L, nextDay.last().bytes)
        UrnetworkDesktopTrafficHistory(file).record(15, firstDay.plusDays(1))
        val history = UrnetworkDesktopTrafficHistory(file).load(firstDay.plusDays(1))
        assertEquals(30, history.size)
        assertEquals(60L, history[28].bytes)
        assertEquals(15L, history[29].bytes)
    }
}
