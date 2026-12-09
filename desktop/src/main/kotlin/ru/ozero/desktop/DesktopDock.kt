package ru.ozero.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import ru.ozero.desktop.settings.DesktopAppMode

@Composable
internal fun DesktopDock(
    mode: DesktopAppMode,
    selectedTab: DesktopTab,
    onSelected: (DesktopTab) -> Unit,
) {
    val adaptiveLabels = mode == DesktopAppMode.SIMPLE
    val verticalScale = if (adaptiveLabels) 1f else min(1f, 1.3f / LocalDensity.current.fontScale)
    val tabs = when (mode) {
        DesktopAppMode.SIMPLE -> listOf(DesktopTab.Home, DesktopTab.SplitTunnel, DesktopTab.Settings)
        DesktopAppMode.EXPERT -> DesktopTab.entries
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding)
            .clip(RoundedCornerShape(OzeroDesktopTokens.DockRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(OzeroDesktopPalette.GlassFillStrong, OzeroDesktopPalette.GlassFill),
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
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { tab ->
            val isSelected = selectedTab == tab
            val tint = if (isSelected) OzeroDesktopPalette.Text else OzeroDesktopPalette.Text2
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(OzeroDesktopTokens.DockButtonRadius))
                    .background(if (isSelected) OzeroDesktopPalette.GlassFillStrong else Color.Transparent)
                    .clickable { onSelected(tab) }
                    .semantics {
                        role = Role.Tab
                        selected = isSelected
                    }
                    .padding(
                        vertical = OzeroDesktopTokens.DockButtonVerticalPadding * verticalScale,
                        horizontal = if (adaptiveLabels) 4.dp else 0.dp,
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
                        modifier = Modifier.size(OzeroDesktopTokens.DockIconSize * verticalScale),
                    )
                    Text(
                        text = if (mode == DesktopAppMode.SIMPLE) {
                            requireNotNull(tab.simpleDockTitle)
                        } else {
                            tab.expertDockTitle
                        },
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontSize = (if (adaptiveLabels) 10.5.sp else 10.sp) * verticalScale,
                            lineHeight = 16.sp * verticalScale,
                        ),
                        color = tint,
                        maxLines = if (adaptiveLabels) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
