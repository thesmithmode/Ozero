package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.logs.LogEntryLayout
import ru.ozero.app.ui.logs.LogEntryPresentation
import ru.ozero.app.ui.logs.LogVisualColors
import ru.ozero.app.ui.logs.SharedLogEntryRow
import ru.ozero.desktop.DesktopPalette
import ru.ozero.desktop.OzeroDesktopPalette

internal const val DESKTOP_LOG_ENTRY_MESSAGE_TAG = "desktop_log_entry_message"

@Composable
internal fun desktopLogColors(): LogVisualColors = LogVisualColors(
    selectedBackground = OzeroDesktopPalette.StateConnected,
    selectedText = OzeroDesktopPalette.Ink,
    secondaryText = OzeroDesktopPalette.Text2,
    border = OzeroDesktopPalette.GlassEdge,
    time = OzeroDesktopPalette.Text3,
    component = OzeroDesktopPalette.Violet,
    message = OzeroDesktopPalette.Text,
    panel = if (OzeroDesktopPalette === DesktopPalette.Dark) Color(0xFF04091A) else OzeroDesktopPalette.Ink2,
)

@Composable
internal fun DesktopLogEntryRow(
    timestamp: String,
    component: String,
    level: DesktopLogStore.Level,
    message: String,
) {
    val levelColor = when (level) {
        DesktopLogStore.Level.ERROR -> OzeroDesktopPalette.StateDanger
        DesktopLogStore.Level.WARN -> OzeroDesktopPalette.Amber
        DesktopLogStore.Level.INFO -> OzeroDesktopPalette.Aqua
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        SharedLogEntryRow(
            entry = LogEntryPresentation(
                timestamp = DesktopLogTimestampFormatter.format(timestamp),
                component = component.take(12),
                level = DesktopLogFilter.levelLabel(level, LocalDesktopLanguageTag.current),
                levelColor = levelColor,
                message = message,
            ),
            layout = LogEntryLayout(
                stacked = maxWidth < 620.dp || LocalDensity.current.fontScale > 1f,
                wrapMetadata = true,
                timeWidth = 140.dp,
                componentWidth = 88.dp,
                levelWidth = 108.dp,
                messageLines = Int.MAX_VALUE,
                stackedMessageLines = Int.MAX_VALUE,
            ),
            colors = desktopLogColors(),
            messageModifier = Modifier.testTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG),
        )
    }
}
