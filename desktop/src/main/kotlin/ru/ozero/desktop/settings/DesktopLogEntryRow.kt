package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette

internal const val DESKTOP_LOG_ENTRY_MESSAGE_TAG = "desktop_log_entry_message"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DesktopLogEntryRow(
    timestamp: String,
    component: String,
    level: DesktopLogStore.Level,
    message: String,
) {
    val time = DesktopLogTimestampFormatter.format(timestamp)
    val componentLabel = component.take(12)
    val label = DesktopLogFilter.levelLabel(level, LocalDesktopLanguageTag.current)
    val levelColor = when (level) {
        DesktopLogStore.Level.ERROR -> OzeroDesktopPalette.StateDanger
        DesktopLogStore.Level.WARN -> OzeroDesktopPalette.Amber
        DesktopLogStore.Level.INFO -> OzeroDesktopPalette.Aqua
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 620.dp || LocalDensity.current.fontScale > 1f) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LogMetadata(time, OzeroDesktopPalette.Text3)
                    LogMetadata(componentLabel, OzeroDesktopPalette.Violet)
                    LogMetadata(label, levelColor)
                }
                LogMessage(message, Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LogMetadata(time, OzeroDesktopPalette.Text3, Modifier.width(140.dp))
                LogMetadata(componentLabel, OzeroDesktopPalette.Violet, Modifier.width(88.dp))
                LogMetadata(label, levelColor, Modifier.width(108.dp))
                LogMessage(message, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun LogMetadata(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.labelSmall,
        color = color,
    )
}

@Composable
private fun LogMessage(message: String, modifier: Modifier) {
    Text(
        message,
        modifier = modifier.testTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG),
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.labelSmall,
        color = OzeroDesktopPalette.Text,
    )
}
