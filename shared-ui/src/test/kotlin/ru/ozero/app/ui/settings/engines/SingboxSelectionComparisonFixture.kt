package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun SingboxSelectionComparisonFixture(automatic: Boolean, onAutomatic: (Boolean) -> Unit) {
    MaterialTheme {
        Surface {
            Column(Modifier.padding(horizontal = 16.dp)) {
                SingboxAutoSelectionRow(
                    selected = automatic,
                    enabled = true,
                    title = "Automatic selection",
                    description = "Select the fastest available server",
                    modifier = Modifier.testTag("comparison_auto").selectable(
                        selected = automatic, role = Role.RadioButton, onClick = { onAutomatic(true) },
                    ),
                )
                SingboxProfileSelectionRow(
                    selected = !automatic,
                    enabled = true,
                    title = "edge.example",
                    subtitle = "Server · VLESS",
                    modifier = Modifier.testTag("comparison_profile").selectable(
                        selected = !automatic, role = Role.RadioButton, onClick = { onAutomatic(false) },
                    ),
                    status = { Text("37 ms", style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
    }
}
