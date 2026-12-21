@file:Suppress("MatchingDeclarationName")

package ru.ozero.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import ru.ozero.app.ui.theme.OzeroPalette

data class DockTab(
    val id: String,
    val icon: ImageVector,
    val label: String,
)

@Composable
fun BottomDock(
    tabs: List<DockTab>,
    activeTabId: String,
    onTabSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    adaptiveLabels: Boolean = false,
    edge: Color = OzeroPalette.GlassEdge,
    inactive: Color = OzeroPalette.Text2,
) {
    BoxWithConstraints(
        modifier = modifier
            .testTag(BOTTOM_DOCK_TEST_TAG)
            .clip(RoundedCornerShape(DOCK_RADIUS_DP.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.06f),
                        Color.White.copy(alpha = 0.03f),
                    ),
                ),
            )
            .border(
                width = 0.5.dp,
                color = edge,
                shape = RoundedCornerShape(DOCK_RADIUS_DP.dp),
            )
            .padding(vertical = DOCK_PADDING_VERTICAL_DP.dp),
    ) {
        val scale = if (adaptiveLabels) 1f else min(1f, 1.3f / LocalDensity.current.fontScale)
        val labelStyle = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.SemiBold,
            fontSize = (DOCK_LABEL_SIZE_SP * scale).sp,
            lineHeight = (DOCK_LABEL_LINE_HEIGHT_SP * scale).sp,
        )
        val measurer = rememberTextMeasurer()
        val gap = DOCK_GAP_DP.dp
        val widths = tabs.map { tab ->
            val textWidth = measurer.measure(tab.label, labelStyle, softWrap = false).size.width
            maxOf(48.dp, with(LocalDensity.current) { textWidth.toDp() } + 4.dp)
        }
        val gaps = gap * (tabs.size - 1).coerceAtLeast(0)
        val required = widths.fold(gaps) { total, width -> total + width }
        val sideInset = if (required + DOCK_PADDING_HORIZONTAL_DP.dp * 2 <= maxWidth) {
            DOCK_PADDING_HORIZONTAL_DP.dp
        } else {
            4.dp
        }
        val available = maxWidth - sideInset * 2
        val equalWidth = (available - gaps) / tabs.size.coerceAtLeast(1)
        val equal = widths.all { it <= equalWidth }
        // Keep the four destinations together and scroll only when their full labels cannot fit.
        Row(
            modifier = Modifier.padding(horizontal = sideInset)
                .horizontalScroll(rememberScrollState())
                .widthIn(min = maxOf(available, required)),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, tab ->
                DockButton(
                    tab = tab,
                    isActive = tab.id == activeTabId,
                    onClick = { onTabSelected(tab.id) },
                    inactive = inactive,
                    scale = scale,
                    labelStyle = labelStyle,
                    modifier = Modifier
                        .width(if (equal) equalWidth else widths[index])
                        .testTag("$BOTTOM_DOCK_TAB_TEST_TAG_PREFIX${tab.id}"),
                )
            }
        }
    }
}

@Composable
private fun DockButton(
    tab: DockTab,
    isActive: Boolean,
    onClick: () -> Unit,
    inactive: Color,
    scale: Float,
    labelStyle: TextStyle,
    modifier: Modifier = Modifier,
) {
    val tint = if (isActive) MaterialTheme.colorScheme.onSurface else inactive
    val background = if (isActive) Color.White.copy(alpha = 0.10f) else Color.Transparent
    val iconSize = (DOCK_ICON_SIZE_DP * scale).dp
    val verticalPadding = (DOCK_BUTTON_VERTICAL_PADDING_DP * scale).dp
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(DOCK_BUTTON_RADIUS_DP.dp))
            .background(background)
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Tab
                selected = isActive
            }
            .padding(vertical = verticalPadding, horizontal = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = tab.icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(iconSize),
            )
            Text(
                text = tab.label,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                style = labelStyle,
                color = tint,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

private const val DOCK_RADIUS_DP: Int = 28
private const val DOCK_BUTTON_RADIUS_DP: Int = 22
private const val DOCK_PADDING_HORIZONTAL_DP: Int = 8
private const val DOCK_PADDING_VERTICAL_DP: Int = 6
private const val DOCK_GAP_DP: Int = 2
private const val DOCK_ICON_SIZE_DP: Int = 21
private const val DOCK_BUTTON_VERTICAL_PADDING_DP: Int = 8
private const val DOCK_LABEL_SIZE_SP: Float = 10.5f
private const val DOCK_LABEL_LINE_HEIGHT_SP: Float = 16f

const val BOTTOM_DOCK_TEST_TAG: String = "bottom_dock"
const val BOTTOM_DOCK_TAB_TEST_TAG_PREFIX: String = "bottom_dock_tab_"
