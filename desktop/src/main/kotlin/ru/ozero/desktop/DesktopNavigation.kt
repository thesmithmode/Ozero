package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopEngineOption

internal fun desktopNavigationTarget(
    tab: DesktopTab,
    manualEngineId: String?,
): Pair<DesktopTab, SettingsDestination?> =
    if (tab != DesktopTab.Servers) {
        tab to null
    } else {
        DesktopTab.Settings to (desktopHomeEngineSettingsDestination(manualEngineId) ?: SettingsDestination.AutoMode)
    }

internal fun desktopHomeEngineSettingsDestination(engineId: String?): SettingsDestination? = when (engineId) {
    DesktopEngineOption.BYEDPI.name -> SettingsDestination.ByeDpi
    DesktopEngineOption.URNETWORK.name -> SettingsDestination.Urnetwork
    DesktopEngineOption.WARP.name -> SettingsDestination.Warp
    DesktopEngineOption.SINGBOX.name -> SettingsDestination.Singbox
    DesktopEngineOption.FPTN.name -> SettingsDestination.Fptn
    DesktopEngineOption.OPERA.name -> SettingsDestination.Opera
    DesktopEngineOption.TGWSS.name -> SettingsDestination.TelegramWss
    DesktopEngineOption.MASQUE.name -> SettingsDestination.Masque
    DesktopEngineOption.GFVPN.name -> SettingsDestination.GfVpn
    else -> null
}

internal fun shouldOpenEmptyGfVpnSetupFromHome(
    userInitiated: Boolean,
    manualEngineId: String?,
    selectedTab: DesktopTab,
    runtimeSupported: Boolean,
    hasStartInput: Boolean,
): Boolean = userInitiated &&
    manualEngineId == DesktopEngineOption.GFVPN.name &&
    selectedTab == DesktopTab.Home &&
    runtimeSupported &&
    !hasStartInput

internal fun desktopEngineLogLabel(engineId: String?): String =
    DesktopEngineOption.entries.firstOrNull { it.name == engineId }?.displayName ?: "Auto"

internal enum class DesktopTab(
    val icon: OzeroDesktopNavigationIcon,
    val screenTitle: String,
) {
    Home(OzeroDesktopNavigationIcon.Home, "Главная"),
    Servers(OzeroDesktopNavigationIcon.Servers, "Серверы"),
    SplitTunnel(OzeroDesktopNavigationIcon.SplitTunnel, "Туннелирование"),
    Settings(OzeroDesktopNavigationIcon.Settings, "Настройки"),
}

/** Android string resource of the dock label. */
internal fun DesktopTab.dockTitleKey(): String = when (this) {
    DesktopTab.Home -> "tab_main"
    DesktopTab.Servers -> "tab_servers"
    DesktopTab.SplitTunnel -> "tab_tunneling"
    DesktopTab.Settings -> "tab_settings"
}

/**
 * Header title in the UI language; the legacy servers page is distinct from the Params dock label.
 */
@androidx.compose.runtime.Composable
internal fun desktopScreenTitle(tab: DesktopTab, destination: SettingsDestination?): String {
    val key = destination?.titleKey ?: if (destination == null) tab.screenTitleKey else null
    return key?.let { ru.ozero.desktop.settings.desktopString(it) } ?: destination?.title ?: tab.screenTitle
}

private val DesktopTab.screenTitleKey: String?
    get() = when (this) {
        DesktopTab.Home -> "tab_main"
        DesktopTab.Settings -> "settings_title"
        DesktopTab.SplitTunnel -> "tab_tunneling"
        DesktopTab.Servers -> "desktop_servers_heading"
    }

internal enum class SettingsDestination(val title: String, val titleKey: String? = null) {
    AutoMode("Auto-режим", "auto_mode_screen_title"),
    ByeDpi("ByeDPI"),
    Dns("DNS для TUN", "desktop_dns_tun"),
    Fptn("FPTN", "fptn_settings_title"),
    GfVpn("gfVPN"),

    Masque("WARP 2 (MASQUE)", "masque_title"),
    Opera("Opera Proxy"),
    TelegramWss("Telegram WSS"),
    Urnetwork("URnetwork", "urnetwork_settings_title"),
    Warp("WARP"),
    Singbox("Sing-box"),
    Language("Язык", "settings_language_title"),
    Logs("Логи", "logs_title"),
    TrafficStats("Статистика трафика", "stats_traffic_title"),
    Backup("Экспорт / Импорт", "backup_title"),
    About("О приложении", "about_title"),
}
