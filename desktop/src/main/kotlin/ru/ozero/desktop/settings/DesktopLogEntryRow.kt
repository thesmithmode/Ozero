package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ozero.desktop.OzeroDesktopPalette

internal const val DESKTOP_LOG_ENTRY_MESSAGE_TAG = "desktop_log_entry_message"

@Composable
internal fun DesktopLogEntryRow(
    timestamp: String,
    component: String,
    level: DesktopLogStore.Level,
    message: String,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                DesktopLogTimestampFormatter.format(timestamp),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = OzeroDesktopPalette.Text3,
            )
            Text(
                component.take(12),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = OzeroDesktopPalette.Violet,
            )
            Text(
                DesktopLogFilter.levelLabel(level),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = when (level) {
                    DesktopLogStore.Level.ERROR -> OzeroDesktopPalette.StateDanger
                    DesktopLogStore.Level.WARN -> OzeroDesktopPalette.Amber
                    DesktopLogStore.Level.INFO -> OzeroDesktopPalette.Aqua
                },
            )
        }
        Text(
            message,
            modifier = Modifier.fillMaxWidth().testTag(DESKTOP_LOG_ENTRY_MESSAGE_TAG),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = OzeroDesktopPalette.Text,
        )
    }
}
