package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ByeDpiModeSelector(
    title: String,
    simple: String,
    command: String,
    useUiMode: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
    )
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth().testTag("byedpi_mode_segmented"),
    ) {
        SegmentedButton(
            enabled = enabled,
            selected = useUiMode,
            onClick = { onChange(true) },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            modifier = Modifier.testTag("byedpi_mode_ui_segment"),
        ) {
            Text(simple)
        }
        SegmentedButton(
            enabled = enabled,
            selected = !useUiMode,
            onClick = { onChange(false) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            modifier = Modifier.testTag("byedpi_mode_cmd_segment"),
        ) {
            Text(command)
        }
    }
}
