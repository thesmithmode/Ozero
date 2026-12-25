package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.SettingsOptionCard

@Composable
internal fun GfVpnSectionTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier = modifier, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

/** Keep the Android section spacing, labels and selection semantics on both platforms. */
@Composable
internal fun GfVpnModeSection(
    title: String,
    selection: String,
    modes: List<Pair<String, String>>,
    hint: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    testTagPrefix: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        GfVpnSectionTitle(title)
        GfVpnModeSelector(selection, modes, enabled, onSelect, testTagPrefix)
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Android's compact, two-column server mode chooser, shared by both platforms. */
@Composable
fun GfVpnModeSelector(
    selection: String,
    modes: List<Pair<String, String>>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    testTagPrefix: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        modes.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (value, label) ->
                    val tag = testTagPrefix?.let { Modifier.testTag(it + value) } ?: Modifier
                    SettingsOptionCard(
                        label = label,
                        selected = selection == value,
                        enabled = enabled,
                        onClick = { onSelect(value) },
                        modifier = Modifier.weight(1f).then(tag),
                        compact = true,
                    )
                }
            }
        }
    }
}
