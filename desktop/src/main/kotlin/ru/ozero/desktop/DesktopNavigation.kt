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
    DesktopEngineOption.MASTERDNS.name -> SettingsDestination.MasterDns
    DesktopEngineOption.SINGBOX.name -> SettingsDestination.Singbox
    DesktopEngineOption.FPTN.name -> SettingsDestination.Fptn
    DesktopEngineOption.OPERA.name -> SettingsDestination.Opera
    DesktopEngineOption.TGWSS.name -> SettingsDestination.TelegramWss
    DesktopEngineOption.MASQUE.name -> SettingsDestination.Masque
    DesktopEngineOption.GFVPN.name -> SettingsDestination.GfVpn
    else -> null
}

internal fun desktopEngineLogLabel(engineId: String?): String =
    DesktopEngineOption.entries.firstOrNull { it.name == engineId }?.displayName ?: "Auto"

internal enum class DesktopTab(
    val icon: OzeroDesktopNavigationIcon,
    val screenTitle: String,
) {
    Home(OzeroDesktopNavigationIcon.Home, "Главная"),
    Servers(OzeroDesktopNavigationIcon.Servers, "Серверы"),
    SplitTunnel(OzeroDesktopNavigationIcon.SplitTunnel, "Разделение трафика"),
    Settings(OzeroDesktopNavigationIcon.Settings, "Настройки"),
}

/** Android string resource of the dock label (MainScreen simpleDockTabs / expertDockTabs). */
internal fun DesktopTab.dockTitleKey(mode: ru.ozero.desktop.settings.DesktopAppMode): String = when (this) {
    DesktopTab.Home -> "tab_main"
    DesktopTab.Servers -> "tab_servers"
    DesktopTab.SplitTunnel ->
        if (mode == ru.ozero.desktop.settings.DesktopAppMode.SIMPLE) "tab_split_tunnel" else "tab_tunneling"
    DesktopTab.Settings -> "tab_settings"
}

/**
 * Header title in the UI language. Screens Android titles with its own string use it; desktop-only
 * screens (servers, routing) and engine names keep their fixed title.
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
        DesktopTab.Servers, DesktopTab.SplitTunnel -> null
    }

internal enum class SettingsDestination(val title: String, val titleKey: String? = null) {
    AutoMode("Auto-режим", "auto_mode_screen_title"),
    ByeDpi("ByeDPI args"),
    Dns("DNS для TUN"),
    Fptn("FPTN", "fptn_settings_title"),
    GfVpn("gfVPN"),

    // MASQUE is the second transport of the single «WARP» entry, so its screen is titled WARP too.
    Masque("WARP", "settings_warp_title"),
    MasterDns("MasterDNS"),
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
