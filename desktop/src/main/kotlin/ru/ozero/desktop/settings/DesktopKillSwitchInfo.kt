package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import ru.ozero.app.ui.settings.SettingsSwitchOption

internal const val DESKTOP_KILLSWITCH_TAG = "desktop-killswitch-switch"

@Composable
internal fun desktopKillSwitchOption(osName: String = System.getProperty("os.name").orEmpty()): SettingsSwitchOption {
    val protectedPlatform = osName.startsWith("Linux", ignoreCase = true) ||
        osName.startsWith("Windows", ignoreCase = true)
    return SettingsSwitchOption(
        title = desktopString("settings_killswitch_title"),
        summary = desktopString("settings_killswitch_summary"),
        checked = protectedPlatform,
        onCheckedChange = {},
        enabled = false,
        switchTag = DESKTOP_KILLSWITCH_TAG,
    )
}
