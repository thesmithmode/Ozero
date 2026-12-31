package ru.ozero.app.ui.logs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.LocalOzeroMonospace

internal data class LogVisualColors(
    val selectedBackground: Color,
    val selectedText: Color,
    val secondaryText: Color,
    val border: Color,
    val time: Color,
    val component: Color,
    val message: Color,
    val panel: Color,
)

internal data class LogFilterOption(val key: String, val label: String, val tag: String? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharedLogFilterRow(
    items: List<LogFilterOption>,
    selected: String,
    colors: LogVisualColors,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
) {
    val chips: @Composable () -> Unit = {
        items.forEach { item ->
            SharedLogFilterChip(item, item.key == selected, colors) { onPick(item.key) }
        }
    }
    if (wrap) {
        FlowRow(
            modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { chips() }
    } else {
        Row(
            modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            chips()
        }
    }
}

@Composable
private fun SharedLogFilterChip(
    item: LogFilterOption,
    selected: Boolean,
    colors: LogVisualColors,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val border = if (selected) Modifier else Modifier.border(1.dp, colors.border, shape)
    val tag = item.tag?.let { Modifier.testTag(it) } ?: Modifier
    Box(
        modifier = Modifier
            .background(if (selected) colors.selectedBackground else Color.Transparent, shape)
            .then(border)
            .selectable(selected = selected, onClick = onClick)
            .then(tag)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = item.label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) colors.selectedText else colors.secondaryText,
            fontFamily = LocalOzeroMonospace.current,
        )
    }
}

@Composable
internal fun SharedLogPanel(
    colors: LogVisualColors,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.panel),
        border = BorderStroke(1.dp, colors.border),
    ) { content() }
}

internal data class LogEntryPresentation(
    val timestamp: String,
    val component: String,
    val level: String,
    val levelColor: Color,
    val message: String,
)

internal data class LogEntryLayout(
    val stacked: Boolean,
    val wrapMetadata: Boolean,
    val timeWidth: Dp,
    val componentWidth: Dp,
    val levelWidth: Dp,
    val messageLines: Int,
    val stackedMessageLines: Int,
    val metadataLines: Int = Int.MAX_VALUE,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharedLogEntryRow(
    entry: LogEntryPresentation,
    layout: LogEntryLayout,
    colors: LogVisualColors,
    modifier: Modifier = Modifier,
    messageModifier: Modifier = Modifier,
) {
    if (layout.stacked) {
        Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val metadata: @Composable () -> Unit = {
                LogMetadata(entry.timestamp, colors.time, maxLines = layout.metadataLines)
                LogMetadata(entry.component, colors.component, maxLines = layout.metadataLines)
                LogMetadata(entry.level, entry.levelColor, maxLines = layout.metadataLines)
            }
            if (layout.wrapMetadata) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { metadata() }
            } else {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { metadata() }
            }
            LogMessage(entry.message, colors.message, messageModifier.fillMaxWidth(), layout.stackedMessageLines)
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            LogMetadata(entry.timestamp, colors.time, Modifier.width(layout.timeWidth), layout.metadataLines)
            LogMetadata(entry.component, colors.component, Modifier.width(layout.componentWidth), layout.metadataLines)
            LogMetadata(entry.level, entry.levelColor, Modifier.width(layout.levelWidth), layout.metadataLines)
            LogMessage(entry.message, colors.message, messageModifier.weight(1f), layout.messageLines)
        }
    }
}

@Composable
private fun LogMetadata(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text,
        modifier = modifier,
        fontFamily = LocalOzeroMonospace.current,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = maxLines,
    )
}

@Composable
private fun LogMessage(text: String, color: Color, modifier: Modifier, maxLines: Int) {
    Text(
        text,
        modifier = modifier,
        fontFamily = LocalOzeroMonospace.current,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = maxLines,
    )
}

internal data class LogFooterState(
    val count: String,
    val exportLabel: String,
    val clearLabel: String,
    val exportEnabled: Boolean = true,
    val clearEnabled: Boolean = true,
)

internal data class LogFooterActions(val onExport: () -> Unit, val onClear: () -> Unit)
internal data class LogFooterTags(val export: String? = null, val clear: String? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SharedLogFooter(
    state: LogFooterState,
    actions: LogFooterActions,
    colors: LogVisualColors,
    dangerColor: Color,
    modifier: Modifier = Modifier,
    tags: LogFooterTags = LogFooterTags(),
) {
    val separateCount = LocalDensity.current.fontScale > 1f
    FlowRow(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Text(
            text = state.count,
            style = MaterialTheme.typography.labelSmall,
            color = colors.time,
            fontFamily = LocalOzeroMonospace.current,
            modifier = if (separateCount) {
                Modifier.fillMaxWidth()
            } else {
                Modifier.weight(1f).align(Alignment.CenterVertically)
            },
        )
        TextButton(
            onClick = actions.onExport,
            enabled = state.exportEnabled,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = tags.export?.let { Modifier.testTag(it) } ?: Modifier,
        ) {
            Text(state.exportLabel, style = MaterialTheme.typography.labelSmall, color = colors.secondaryText)
        }
        TextButton(
            onClick = actions.onClear,
            enabled = state.clearEnabled,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = tags.clear?.let { Modifier.testTag(it) } ?: Modifier,
        ) {
            Text(state.clearLabel, style = MaterialTheme.typography.labelSmall, color = dangerColor)
        }
    }
}
