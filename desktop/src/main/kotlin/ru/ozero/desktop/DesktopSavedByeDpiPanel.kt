package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategy

internal data class DesktopSavedByeDpiPanel(
    val entries: List<DesktopSavedByeDpiStrategy> = emptyList(),
    val activeArgs: String? = null,
    val edit: (String?, String, String) -> Boolean = { _, _, _ -> false },
    val pin: (String, Boolean) -> Boolean = { _, _ -> false },
    val delete: (String) -> Boolean = { false },
    val apply: (String) -> Boolean = { false },
)
