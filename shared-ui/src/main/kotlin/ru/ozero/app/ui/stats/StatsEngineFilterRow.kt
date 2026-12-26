package ru.ozero.app.ui.stats

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsEngineFilterRow(
    engines: List<String>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onClear: () -> Unit,
    clearLabel: String,
    colorForEngine: (String) -> Color,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        engines.forEach { engineId ->
            val color = colorForEngine(engineId)
            FilterChip(
                selected = engineId in selected,
                onClick = { onToggle(engineId) },
                label = { Text(engineId) },
                leadingIcon = {
                    Surface(
                        modifier = Modifier.size(8.dp),
                        shape = CircleShape,
                        color = color,
                        content = {},
                    )
                },
                modifier = Modifier.testTag("engine_filter_$engineId"),
            )
        }
        if (selected.isNotEmpty()) {
            TextButton(onClick = onClear) {
                Text(clearLabel)
            }
        }
    }
}
