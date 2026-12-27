package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import ru.ozero.app.ui.settings.SettingsSwitchContent
import ru.ozero.app.ui.settings.SettingsSwitchOption

internal const val DESKTOP_KILLSWITCH_TAG = "desktop-killswitch-switch"

/**
 * Why the Android Killswitch switch is fixed «on» in the desktop build, or null when the platform
 * has no TUN protection (the switch is then shown off).
 */
internal fun desktopKillSwitchPlatformDetail(osName: String): String? = when {
    osName.startsWith("Linux", ignoreCase = true) ->
        "Защита действует во время активного полнотуннельного подключения: маршрут TUN блокирует обход VPN " +
            "при сбое. Без активного подключения системный трафик не блокируется; настройка отдельно не отключается."
    osName.startsWith("Windows", ignoreCase = true) ->
        "Защита действует во время активного полнотуннельного подключения или режима обхода локальной сети: " +
            "сетевые фильтры блокируют обход VPN при сбое. Без активного подключения трафик не блокируется; " +
            "настройка отдельно не отключается."
    else -> null
}

@Composable
internal fun desktopKillSwitchOption(osName: String = System.getProperty("os.name").orEmpty()): SettingsSwitchOption {
    val platformDetail = desktopKillSwitchPlatformDetail(osName)
    val detail = platformDetail?.let {
        if (LocalDesktopLanguageTag.current == "ru") {
            it
        } else {
            desktopString(
                if (osName.startsWith("Linux", ignoreCase = true)) "desktop_kill_linux" else "desktop_kill_windows",
            )
        }
    }
    return SettingsSwitchOption(
        title = desktopString("settings_killswitch_title"),
        summary = desktopString("settings_killswitch_summary"),
        checked = platformDetail != null,
        onCheckedChange = {},
        enabled = false,
        switchTag = DESKTOP_KILLSWITCH_TAG,
        detail = detail,
    )
}

@Composable
internal fun DesktopKillSwitchRow(osName: String = System.getProperty("os.name").orEmpty()) {
    SettingsSwitchContent(desktopKillSwitchOption(osName))
}
