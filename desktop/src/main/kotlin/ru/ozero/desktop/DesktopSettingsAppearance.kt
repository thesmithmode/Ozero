package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopAppMode

internal data class DesktopSettingsAppearance(
    val appMode: DesktopAppMode,
    val onAppModeSelected: (DesktopAppMode) -> Unit,
    /** Stored UI language preference; null follows the system language like Android. */
    val languageTag: String? = null,
)
