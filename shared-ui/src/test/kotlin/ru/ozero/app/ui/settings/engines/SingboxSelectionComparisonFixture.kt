package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun SingboxSelectionComparisonFixture(automatic: Boolean, onAutomatic: (Boolean) -> Unit) {
    var expanded by remember { mutableStateOf(true) }
    var sortByName by remember { mutableStateOf(false) }
    var timeout by remember { mutableIntStateOf(3) }
    OzeroTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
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
                SingboxChainHeading(
                    title = "sing-box chain",
                    summary = "The selected server connects through this chain.",
                    empty = "No chain configured",
                )
                SingboxSubscriptionHeader(
                    title = "Example subscription",
                    status = "Updated · 1 server",
                    expanded = expanded,
                    failed = false,
                    modifier = Modifier.testTag("comparison_subscription").clickable { expanded = !expanded },
                ) {
                    TextButton(onClick = {}) { Text("Test", style = MaterialTheme.typography.labelSmall) }
                }
                if (expanded) {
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
                SingboxSortChoice(
                    label = "Sort by name",
                    selected = sortByName,
                    enabled = true,
                    modifier = Modifier.testTag("comparison_sort").selectable(
                        selected = sortByName, role = Role.RadioButton, onClick = { sortByName = true },
                    ),
                )
                SingboxProbeTimeoutSection(
                    seconds = timeout,
                    label = "Probe timeout",
                    valueLabel = "$timeout seconds",
                    hint = "Timeout for each server: 1–10 seconds.",
                    enabled = true,
                    onChange = { timeout = it },
                )
            }
        }
    }
}
