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
    val simpleDockTitle: String?,
    val expertDockTitle: String,
    val icon: OzeroDesktopNavigationIcon,
    val screenTitle: String,
) {
    Home("Главная", "Главная", OzeroDesktopNavigationIcon.Home, "Главная"),
    Servers(null, "Параметры", OzeroDesktopNavigationIcon.Servers, "Серверы"),
    SplitTunnel("Раздельное", "Туннелирование", OzeroDesktopNavigationIcon.SplitTunnel, "Разделение трафика"),
    Settings("Настройки", "Настройки", OzeroDesktopNavigationIcon.Settings, "Настройки"),
}

internal enum class SettingsDestination(val title: String) {
    AutoMode("Auto-режим"),
    ByeDpi("ByeDPI args"),
    Dns("DNS для TUN"),
    Fptn("FPTN"),
    GfVpn("gfVPN"),
    Masque("WARP 2 (MASQUE)"),
    MasterDns("MasterDNS"),
    Opera("Opera Proxy"),
    TelegramWss("Telegram WSS"),
    Urnetwork("URnetwork"),
    Warp("WARP"),
    Singbox("Sing-box"),
    Language("Язык"),
    Logs("Логи"),
    TrafficStats("Статистика трафика"),
    Backup("Экспорт / Импорт"),
    About("О приложении"),
}
