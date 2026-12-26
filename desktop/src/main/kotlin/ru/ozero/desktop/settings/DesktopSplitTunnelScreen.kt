package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import ru.ozero.shared.routingui.AllAppsLanControl

internal const val DESKTOP_SPLIT_TUNNEL_SCROLL_TAG = "desktop_split_tunnel_scroll"

@Composable
internal fun DesktopSplitTunnelModeSelector(
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
) {
    AllAppsLanControl(
        allAppsLabel = desktopString("settings_split_mode_all"),
        bypassLanLabel = if (LocalDesktopLanguageTag.current == "ru") {
            "Обход локальной сети"
        } else {
            desktopString("settings_split_mode_bypass_lan")
        },
        bypassLan = selectedMode == DesktopSplitTunnelMode.BYPASS_LAN,
        onBypassLanChange = { enabled ->
            onModeChange(if (enabled) DesktopSplitTunnelMode.BYPASS_LAN else DesktopSplitTunnelMode.ALL)
        },
    )
}
