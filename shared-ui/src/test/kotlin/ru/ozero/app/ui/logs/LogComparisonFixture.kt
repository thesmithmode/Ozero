package ru.ozero.app.ui.logs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal val logComparisonInput = "vless://secret@example.invalid " +
    List(16) { "diagnostic message" }.joinToString(" ")

@Composable
internal fun LogComparisonFixture(safeMessage: String) {
    var selected by remember { mutableStateOf("all") }
    val colors = LogVisualColors(
        selectedBackground = Color(0xff159e8f),
        selectedText = Color.Black,
        secondaryText = Color.LightGray,
        border = Color.Gray,
        time = Color.LightGray,
        component = Color(0xffaa88ff),
        message = Color.White,
        panel = Color(0xff04091a),
    )
    MaterialTheme {
        Surface {
            Column(Modifier.size(360.dp, 500.dp).testTag("logs_comparison_viewport")) {
                SharedLogFilterRow(
                    items = listOf(
                        LogFilterOption("all", "All", "comparison_log_all"),
                        LogFilterOption("error", "Error", "comparison_log_error"),
                    ),
                    selected = selected,
                    colors = colors,
                    onPick = { selected = it },
                    wrap = true,
                )
                SharedLogPanel(colors = colors, modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    SharedLogEntryRow(
                        entry = LogEntryPresentation("12:34:56.000", "Desktop", "ERROR", Color.Red, safeMessage),
                        layout = LogEntryLayout(
                            stacked = true,
                            wrapMetadata = true,
                            timeWidth = 72.dp,
                            componentWidth = 80.dp,
                            levelWidth = 40.dp,
                            messageLines = Int.MAX_VALUE,
                            stackedMessageLines = Int.MAX_VALUE,
                        ),
                        colors = colors,
                        modifier = Modifier.padding(10.dp).testTag("comparison_log_row"),
                        messageModifier = Modifier.testTag("comparison_log_message"),
                    )
                }
                SharedLogFooter(
                    state = LogFooterState("1 / 1", "Export", "Clear"),
                    actions = LogFooterActions(onExport = {}, onClear = {}),
                    colors = colors,
                    dangerColor = Color.Red,
                    modifier = Modifier.padding(horizontal = 16.dp),
                    tags = LogFooterTags("comparison_log_export", "comparison_log_clear"),
                )
            }
        }
    }
}
