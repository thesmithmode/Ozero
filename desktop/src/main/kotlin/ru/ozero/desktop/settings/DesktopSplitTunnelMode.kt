package ru.ozero.desktop.settings

enum class DesktopSplitTunnelMode { ALL, BYPASS_LAN }

internal fun desktopSplitTunnelModeSummary(mode: DesktopSplitTunnelMode): String = when (mode) {
    DesktopSplitTunnelMode.ALL ->
        "Обход локальной сети выключен для движков с системной маршрутизацией."
    DesktopSplitTunnelMode.BYPASS_LAN ->
        "Обход локальной сети включён для движков с системной маршрутизацией."
}
