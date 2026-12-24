package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class DesktopConnectionDiagnosticsLocalExitTest {
    @ParameterizedTest
    @CsvSource(
        "sing-box config rejected (exit 17).|" +
            "sing-box отклонил конфигурацию (код завершения: 17). Проверьте профиль и журнал.",
        "sing-box exited during startup (exit 127).|" +
            "sing-box завершил работу при запуске (код завершения: 127). Подробности в журнале.",
        "sing-box process exited (exit -2147483648).|" +
            "Процесс sing-box завершил работу (код завершения: -2147483648). Подробности в журнале.",
        "sing-box validation timed out.|" +
            "Истекло время проверки конфигурации sing-box. Проверьте профиль и повторите попытку.",
        "sing-box did not become ready before startup timed out.|" +
            "sing-box не запустился за отведённое время. Подробности доступны в журнале.",
        delimiter = '|',
    )
    fun `known local process outcomes retain safe actionable information`(raw: String, expected: String) {
        assertEquals(expected, DesktopConnectionDiagnostics.sanitizeMessage(raw, "fallback"))
        assertEquals(expected, DesktopConnectionDiagnostics.sanitizeFailure(IllegalStateException(raw), "fallback"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "sing-box config rejected (exit 2147483648).",
            "sing-box config rejected (exit 00017).",
            "sing-box exited during startup (exit -0).",
            "sing-box exited during startup (exit 17). Unexpected extra text",
            "Extra text: sing-box exited during startup (exit 17).",
            "sing-box arbitrary startup error",
        ],
    )
    fun `unrecognized or malformed process reports retain the generic UI fallback`(raw: String) {
        assertEquals(
            "Не удалось запустить sing-box. Подробности и причина ошибки доступны в журнале.",
            DesktopConnectionDiagnostics.sanitizeMessage(raw, "fallback"),
        )
    }
}
