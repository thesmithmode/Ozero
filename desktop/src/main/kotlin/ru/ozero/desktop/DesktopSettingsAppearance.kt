package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode

internal data class DesktopSettingsAppearance(
    val appMode: DesktopAppMode,
    val onAppModeSelected: (DesktopAppMode) -> Unit,
    val colorMode: DesktopColorMode,
    val colorModeSaveError: String?,
    val onColorModeSelected: (DesktopColorMode) -> Unit,
)
