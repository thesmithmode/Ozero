package ru.ozero.desktop.settings

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopLogPresentationMatrixTest {
    @Test
    fun `severity and component matrix retains source order and exact component matching`() {
        val lines = listOf(
            "2026-12-10T00:00:00Z INFO [core] start",
            "2026-12-10T00:00:01Z WARN [core] retry",
            "2026-12-10T00:00:02Z ERROR [core] failed",
            "2026-12-10T00:00:03Z ERROR [core-extra] failed",
            "2026-12-10T00:00:04Z DEBUG [core] ignored",
            "malformed log line",
        )
        val expectedByThreshold = mapOf(
            "INFO" to listOf("INFO", "WARN", "ERROR", "ERROR"),
            "WARN" to listOf("WARN", "ERROR", "ERROR"),
            "ERROR" to listOf("ERROR", "ERROR"),
            "unknown" to listOf("INFO", "WARN", "ERROR", "ERROR"),
        )

        expectedByThreshold.forEach { (threshold, expected) ->
            val actual = DesktopLogFilter.filter(lines, DesktopLogFilter.ALL, threshold).map { it.level.name }
            assertEquals(expected, actual)
        }
        assertEquals(
            listOf("WARN", "ERROR"),
            DesktopLogFilter.filter(lines, "core", "WARN").map { it.level.name },
        )
        assertEquals(listOf("Все", "core", "core-extra"), DesktopLogFilter.components(lines))
        assertEquals(
            "<redacted-token>",
            DesktopLogFilter.parse("2026-12-10T00:00:00Z ERROR [core] " + "x".repeat(10_000))?.message,
        )
    }

    @Test
    fun `filter display names preserve unknown labels and parsed source`() {
        assertEquals("Информация", DesktopLogFilter.levelLabel(DesktopLogStore.Level.INFO))
        assertEquals("Предупреждение", DesktopLogFilter.levelLabel(DesktopLogStore.Level.WARN))
        assertEquals("Ошибка", DesktopLogFilter.levelLabel(DesktopLogStore.Level.ERROR))
        assertEquals("CUSTOM", DesktopLogFilter.levelFilterLabel("CUSTOM"))

        val source = "timestamp INFO [component] original text"
        val entry = requireNotNull(DesktopLogFilter.parse(source))
        assertEquals(source, entry.source)
        assertEquals("timestamp", entry.timestamp)
        assertEquals("original text", entry.message)
    }

    @Test
    fun `timestamp matrix formats offsets in selected zone and preserves unformattable inputs`() {
        val cases = listOf(
            "2026-03-08T06:59:59Z" to "2026-03-08 01:59:59",
            "2026-03-08T07:00:00Z" to "2026-03-08 03:00:00",
            "2026-11-30T14:00:00+03:00" to "2026-11-30 06:00:00",
        )
        cases.forEach { (source, expected) ->
            val formatted = DesktopLogTimestampFormatter.format(
                source,
                ZoneId.of("America/New_York"),
                Locale.US,
            )
            assertEquals(expected, formatted)
        }
        listOf("", "not-a-time", "2026-13-40T99:99:99Z").forEach { source ->
            assertEquals(source, DesktopLogTimestampFormatter.format(source, ZoneId.of("UTC"), Locale.US))
        }
        val extreme = Instant.MIN
        assertEquals(
            extreme.toString(),
            DesktopLogTimestampFormatter.format(extreme, ZoneId.of("UTC"), Locale.US),
        )
    }

    @Test
    fun `connection diagnostics prioritize route conflicts and match engine tokens safely`() {
        val conflict =
            "Обнаружен конфликт сетевых маршрутов. " +
                "Отключите другой VPN и повторите подключение."
        val generic =
            "Не удалось выполнить операцию VPN. " +
                "Подробности и причина ошибки доступны в журнале."
        val masque = "Не удалось запустить MASQUE. " +
            "Подробности и причина ошибки доступны в журнале."
        val opera = "Не удалось запустить Opera. " +
            "Подробности доступны в журнале."
        val dependency = "Необходимый системный компонент недоступен. " +
            "Установите его и повторите попытку."
        val cases = listOf(
            "MASQUE route conflict" to conflict,
            "MASQUE startup timed out" to masque,
            "opera process failed" to opera,
            "cooperating service failed" to generic,
            "dependency unavailable" to dependency,
            "operation interrupted" to "Подключение отменено.",
        )
        cases.forEach { (input, expected) ->
            assertEquals(expected, DesktopConnectionDiagnostics.sanitizeMessage(input, "fallback"), input)
        }
        assertEquals(
            "Ошибка сети",
            DesktopConnectionDiagnostics.sanitizeMessage("Ошибка сети", "fallback"),
        )
        assertEquals(
            "Время ожидания подключения истекло. " +
                "Проверьте интернет-соединение и повторите попытку.",
            DesktopConnectionDiagnostics.sanitizeMessage("   ", "timeout"),
        )
    }
}
