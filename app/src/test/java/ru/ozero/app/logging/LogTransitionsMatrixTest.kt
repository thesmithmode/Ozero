package ru.ozero.app.logging

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.logging.LegacyLogRedaction
import java.io.File
import java.util.Calendar
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class LogTransitionsMatrixTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `rotation boundary separates only two nonempty records when requested`() {
        val old = File(dir, "old").apply { writeText("old") }
        val current = File(dir, "current").apply { writeText("new") }
        assertEquals("oldnew", LogTailReader.readTail(current, old, 6))
        assertEquals("old\nnew", LogTailReader.readTail(current, old, 6, true))
        old.writeText("old\n")
        assertEquals("old\nnew", LogTailReader.readTail(current, old, 7, true))
        assertEquals("new", LogTailReader.readTail(current, old, 3, true))
        current.writeText("")
        assertEquals("old\n", LogTailReader.readTail(current, old, 7, true))
    }

    @Test
    fun `folded credentials and host arrays stop redacting at a new record`() {
        val state = LegacyLogRedaction()
        assertEquals("Authorization: <redacted>", state.line("Authorization:"))
        assertEquals("<redacted>", state.line("  Bearer"))
        assertEquals("<redacted>", state.line("  secret"))
        assertEquals("INFO [app] ready", state.line("INFO [app] ready"))
        assertEquals("\"host\":[", state.line("\"host\":["))
        assertEquals("<redacted>", state.line("  \"private.example\","))
        assertEquals("<redacted>, \"port\":443", state.line("  ], \"port\":443"))
        assertEquals("INFO [app] done", state.line("INFO [app] done"))
    }

    @Test
    fun `parser keeps error continuations until next valid record`() {
        val text = listOf(
            "2026-05-25 10:00:00.000 ERROR [io] Net: failed",
            "  detail",
            "LOGCAT ignored",
            "2026-05-25 10:00:01.000 INFO [io] Net: recovered",
            "  detail after recovery",
        ).joinToString("\n")
        assertEquals(listOf("failed", "recovered"), UnifiedLogFileParser.parseAll(text).map { it.message })
        assertEquals(
            "2026-05-25 10:00:00.000 ERROR [io] Net: failed\n  detail\n",
            UnifiedLogFileParser.filterByLevel(text, LogLevel.ERROR),
        )
    }

    @Test
    fun `logcat timestamps select year relative to current month and retain empty message`() {
        val currentMonth = Calendar.getInstance().get(Calendar.MONTH) + 1
        for (month in listOf(currentMonth, 12).distinct()) {
            val line = "%02d-15 01:02:03.004 123 456 W Tag:".format(java.util.Locale.US, month)
            val parsed = assertNotNull(LogcatLineParser.parse(line, nowYear = 2026))
            val calendar = Calendar.getInstance().apply { timeInMillis = parsed.timestampMs }
            assertEquals(if (month - currentMonth > 6) 2025 else 2026, calendar.get(Calendar.YEAR))
            assertEquals(month, calendar.get(Calendar.MONTH) + 1)
            assertEquals(123, parsed.pid)
            assertEquals("", parsed.message)
        }
    }
}
