package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopString
import ru.ozero.shared.routing.routingEditorText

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
    DesktopEngineOption.MASQUE.name -> SettingsDestination.Masque
    DesktopEngineOption.GFVPN.name -> SettingsDestination.GfVpn
    else -> null
}

internal fun desktopEngineLogLabel(engineId: String?): String =
    DesktopEngineOption.entries.firstOrNull { it.name == engineId }?.displayName ?: "Auto"

internal enum class DesktopTab(val icon: OzeroDesktopNavigationIcon) {
    Home(OzeroDesktopNavigationIcon.Home),
    Servers(OzeroDesktopNavigationIcon.Servers),
    SplitTunnel(OzeroDesktopNavigationIcon.SplitTunnel),
    Settings(OzeroDesktopNavigationIcon.Settings),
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
    if (destination != null) {
        return destination.titleKey?.let { desktopString(it) } ?: destination.title
    }
    return when (tab) {
        DesktopTab.Home -> desktopString("tab_main")
        DesktopTab.Settings -> desktopString("settings_title")
        DesktopTab.SplitTunnel -> routingEditorText("policy_title", LocalDesktopLanguageTag.current)
        DesktopTab.Servers -> desktopString("desktop_servers_heading")
    }
}

internal enum class SettingsDestination(val title: String, val titleKey: String? = null) {
    Servers("Серверы — Double-hop", "servers_title"),
    AutoMode("Auto-режим", "auto_mode_screen_title"),
    ByeDpi("ByeDPI"),
    Dns("DNS для TUN", "desktop_dns_tun"),
    Fptn("FPTN", "fptn_settings_title"),
    GfVpn("gfVPN"),

    Masque("WARP (MASQUE)", "masque_title"),
    Opera("Opera Proxy"),
    Urnetwork("URnetwork", "urnetwork_settings_title"),
    Warp("WARP"),
    Singbox("Sing-box"),
    Language("Язык", "settings_language_title"),
    Logs("Логи", "logs_title"),
    TrafficStats("Статистика трафика", "stats_traffic_title"),
    Backup("Экспорт / Импорт", "backup_title"),
    About("О приложении", "about_title"),
}
