package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopStrings

/** Translate only known sanitized diagnostics; do not interpret arbitrary process output. */
internal object DesktopDiagnosticText {
    private val keys = listOf(
        "dialog_handover_cancelled", "diagnostic_route_conflict", "diagnostic_masque", "diagnostic_byedpi",
        "diagnostic_singbox_leased", "diagnostic_singbox", "diagnostic_fptn", "diagnostic_opera",
        "diagnostic_dependency", "diagnostic_timeout", "diagnostic_generic", "diagnostic_validation_timeout",
        "diagnostic_start_timeout",
    )
    private val exits = listOf(
        Regex("sing-box отклонил конфигурацию \\(код завершения: (-?[0-9]+)\\)\\. Проверьте профиль и журнал\\.") to
            "diagnostic_config_rejected",
        Regex("sing-box завершил работу при запуске \\(код завершения: (-?[0-9]+)\\)\\. Подробности в журнале\\.") to
            "diagnostic_start_exit",
        Regex("Процесс sing-box завершил работу \\(код завершения: (-?[0-9]+)\\)\\. Подробности в журнале\\.") to
            "diagnostic_process_exit",
    )

    fun isKnown(message: String): Boolean =
        keys.any { DesktopStrings.get(it, "ru") == message } ||
            exits.any { (pattern, _) ->
                val code = pattern.matchEntire(message)?.groupValues?.get(1)
                code != null && code.toIntOrNull()?.toString() == code
            }

    fun render(message: String, language: String): String {
        val translatedExits = exits.fold(message) { text, (pattern, key) ->
            pattern.replace(text) { match ->
                val raw = match.groupValues[1]
                val code = raw.toIntOrNull()?.takeIf { it.toString() == raw }
                if (code == null) match.value else DesktopStrings.get(key, language, code.toString())
            }
        }
        return keys.fold(translatedExits) { text, key ->
            val russian = DesktopStrings.get(key, "ru")
            if (russian in text) text.replace(russian, DesktopStrings.get(key, language)) else text
        }
    }
}
