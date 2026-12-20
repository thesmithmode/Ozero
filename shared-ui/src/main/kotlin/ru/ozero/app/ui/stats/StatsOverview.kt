package ru.ozero.app.ui.stats

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T : Enum<T>> StatsPeriods(
    options: List<T>,
    current: T,
    onSelect: (T) -> Unit,
    label: @Composable (T) -> String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { tf ->
            FilterChip(
                selected = tf == current,
                onClick = { onSelect(tf) },
                label = { Text(label(tf)) },
                colors = FilterChipDefaults.filterChipColors(),
                modifier = Modifier.testTag("tf_${tf.name.lowercase()}"),
            )
        }
    }
}

@Composable
internal fun StatsSummary(received: String, sent: String, sessions: String) {
    val content: @Composable () -> Unit = {
        Text(
            text = "↓ $received",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Aqua,
        )
        Text(
            text = "↑ $sent",
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Amber,
        )
        Text(
            text = sessions,
            style = MaterialTheme.typography.bodySmall,
            color = OzeroPalette.Text3,
        )
    }
    if (LocalDensity.current.fontScale > 1f) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            content()
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}
