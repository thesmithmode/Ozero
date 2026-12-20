package ru.ozero.desktop

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.components.BottomDock
import ru.ozero.app.ui.components.DockTab
import ru.ozero.desktop.settings.desktopString

internal val desktopDockHeight = with(OzeroDesktopTokens) {
    DockVerticalPadding * 2 + DockButtonVerticalPadding * 2 + DockIconSize + 3.dp + 16.dp
}

@Composable
internal fun DesktopDock(
    selectedTab: DesktopTab,
    onSelected: (DesktopTab) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 360.dp || maxHeight < 720.dp || LocalDensity.current.fontScale > 1f
        BottomDock(
            tabs = DesktopTab.entries.map { DockTab(it.dockId, it.icon.vector, desktopString(it.dockTitleKey())) },
            activeTabId = selectedTab.dockId,
            onTabSelected = { id -> onSelected(DesktopTab.entries.first { it.dockId == id }) },
            modifier = Modifier.fillMaxWidth().padding(
                start = OzeroDesktopTokens.MainHorizontalPadding,
                end = OzeroDesktopTokens.MainHorizontalPadding,
                top = if (compact) 4.dp else 0.dp,
                bottom = if (compact) 4.dp else OzeroDesktopTokens.MainBottomSpacing,
            ),
            adaptiveLabels = compact,
            edge = OzeroDesktopPalette.GlassEdge,
            inactive = OzeroDesktopPalette.Text2,
        )
    }
}

private val DesktopTab.dockId: String
    get() = when (this) {
        DesktopTab.Home -> "home"
        DesktopTab.Servers -> "servers"
        DesktopTab.SplitTunnel -> "split_tunnel"
        DesktopTab.Settings -> "settings"
    }
