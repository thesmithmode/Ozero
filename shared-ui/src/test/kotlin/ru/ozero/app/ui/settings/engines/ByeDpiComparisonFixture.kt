package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.ByeDpiUiSettings

@Composable
internal fun ByeDpiComparisonFixture(
    title: String,
    simpleLabel: String,
    commandLabel: String,
    labels: @Composable (ByeDpiUiSettings) -> Map<String, String>,
) {
    var simple by remember { mutableStateOf(true) }
    var settings by remember { mutableStateOf(ByeDpiUiSettings.DEFAULT) }
    var command by remember { mutableStateOf("-Kt,h -o1 -e97 -An") }
    OzeroTheme {
        Surface {
            Column(
                Modifier.size(360.dp, 700.dp).testTag("byedpi_comparison_viewport")
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ByeDpiModeSelector(title, simpleLabel, commandLabel, simple, { simple = it })
                if (simple) {
                    SharedByeDpiUiModeSection(settings, labels(settings), onChange = { settings = it })
                } else {
                    OutlinedTextField(
                        command, { command = it }, Modifier.fillMaxWidth(), label = { Text("ByeDPI args") },
                    )
                }
            }
        }
    }
}
