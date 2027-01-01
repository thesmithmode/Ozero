package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun SingboxSortChoice(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun SingboxProbeTimeoutSection(
    seconds: Int,
    label: String,
    valueLabel: String,
    hint: String,
    enabled: Boolean,
    onChange: (Int) -> Unit,
    onChangeFinished: () -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = label, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(4.dp))
        Text(text = valueLabel, style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = seconds.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            onValueChangeFinished = onChangeFinished,
            valueRange = 1f..10f,
            steps = 8,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("singbox_probe_timeout_slider"),
        )
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun SingboxAdvancedSortSection(
    title: String,
    options: List<Pair<Boolean, String>>,
    sortByName: Boolean,
    enabled: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    options.forEach { (byName, label) ->
        val selected = sortByName == byName
        SingboxSortChoice(
            label = label,
            selected = selected,
            enabled = enabled,
            modifier = Modifier.testTag("singbox-sort-" + if (byName) "name" else "latency")
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = { onSelect(byName) },
                ),
        )
    }
}

@Composable
internal fun SingboxAdvancedDnsSection(
    title: String,
    summary: String,
    options: List<Pair<String, String>>,
    selectedId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(4.dp))
    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(4.dp))
    options.forEach { (id, name) ->
        SingboxSortChoice(
            label = name,
            selected = id == selectedId,
            enabled = enabled,
            modifier = Modifier.selectable(
                selected = id == selectedId,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = { onSelect(id) },
            ),
        )
    }
}
