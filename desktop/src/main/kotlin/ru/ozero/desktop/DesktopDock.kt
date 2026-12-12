package ru.ozero.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ozero.desktop.settings.DesktopAppMode

internal val desktopDockHeight = with(OzeroDesktopTokens) {
    DockVerticalPadding * 2 + DockButtonVerticalPadding * 2 + DockIconSize + 3.dp + 16.dp
}

@Composable
internal fun DesktopDock(
    mode: DesktopAppMode,
    selectedTab: DesktopTab,
    onSelected: (DesktopTab) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 360.dp || maxHeight < 720.dp || LocalDensity.current.fontScale > 1f
        val labelWidth = (maxWidth - OzeroDesktopTokens.MainHorizontalPadding * 2) / LocalDensity.current.fontScale
        DesktopDockRow(
            mode, selectedTab, onSelected,
            compact = compact,
            shortLabels = mode == DesktopAppMode.EXPERT && labelWidth < 390.dp,
            stackTabs = labelWidth < if (mode == DesktopAppMode.EXPERT) 300.dp else 285.dp,
            widenTunnelTab = labelWidth < 510.dp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopDockRow(
    mode: DesktopAppMode,
    selectedTab: DesktopTab,
    onSelected: (DesktopTab) -> Unit,
    compact: Boolean,
    shortLabels: Boolean,
    stackTabs: Boolean,
    widenTunnelTab: Boolean,
) {
    val tabs = when (mode) {
        DesktopAppMode.SIMPLE -> listOf(DesktopTab.Home, DesktopTab.SplitTunnel, DesktopTab.Settings)
        DesktopAppMode.EXPERT -> DesktopTab.entries
    }
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = OzeroDesktopTokens.MainHorizontalPadding,
                end = OzeroDesktopTokens.MainHorizontalPadding,
                top = if (compact) 4.dp else 0.dp,
                bottom = if (compact) 4.dp else OzeroDesktopTokens.MainBottomSpacing,
            )
            .testTag("bottom_dock")
            .clip(RoundedCornerShape(OzeroDesktopTokens.DockRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.03f)),
                ),
            )
            .border(
                0.5.dp,
                OzeroDesktopPalette.GlassEdge,
                RoundedCornerShape(OzeroDesktopTokens.DockRadius),
            )
            .padding(
                horizontal = OzeroDesktopTokens.DockHorizontalPadding,
                vertical = OzeroDesktopTokens.DockVerticalPadding,
            ),
        horizontalArrangement = Arrangement.spacedBy(OzeroDesktopTokens.DockGap),
        maxItemsInEachRow = if (stackTabs) 2 else tabs.size,
    ) {
        tabs.forEach { tab ->
            val isSelected = selectedTab == tab
            val tint = if (isSelected) MaterialTheme.colorScheme.onSurface else OzeroDesktopPalette.Text2
            val title = when {
                mode == DesktopAppMode.SIMPLE -> requireNotNull(tab.simpleDockTitle)
                shortLabels && tab == DesktopTab.Servers -> tab.screenTitle
                shortLabels && tab == DesktopTab.SplitTunnel -> "Трафик"
                else -> tab.expertDockTitle
            }
            val weight = when {
                stackTabs -> 1f
                shortLabels -> if (tab == DesktopTab.Settings) 1.2f else 1f
                widenTunnelTab && mode == DesktopAppMode.EXPERT && tab == DesktopTab.SplitTunnel -> 1.45f
                else -> 1f
            }
            Box(
                modifier = Modifier
                    .weight(weight)
                    .testTag("bottom_dock_tab_${tab.dockId}")
                    .clip(RoundedCornerShape(OzeroDesktopTokens.DockButtonRadius))
                    .background(if (isSelected) Color.White.copy(alpha = 0.10f) else Color.Transparent)
                    .clickable { onSelected(tab) }
                    .semantics {
                        role = Role.Tab
                        selected = isSelected
                        if (shortLabels && tab == DesktopTab.SplitTunnel) contentDescription = tab.screenTitle
                    }
                    .padding(
                        vertical = OzeroDesktopTokens.DockButtonVerticalPadding,
                        horizontal = 4.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    OzeroDesktopNavigationIcon(
                        icon = tab.icon,
                        tint = tint,
                        modifier = Modifier.size(OzeroDesktopTokens.DockIconSize),
                    )
                    Text(
                        text = title,
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.5.sp,
                            lineHeight = 16.sp,
                        ),
                        color = tint,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

private val DesktopTab.dockId: String
    get() = when (this) {
        DesktopTab.Home -> "home"
        DesktopTab.Servers -> "servers"
        DesktopTab.SplitTunnel -> "split_tunnel"
        DesktopTab.Settings -> "settings"
    }
