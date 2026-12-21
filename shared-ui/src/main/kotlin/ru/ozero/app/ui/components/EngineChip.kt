package ru.ozero.app.ui.components

import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ru.ozero.enginescore.EngineId

@Composable
fun EngineChip(
    engine: EngineId?,
    selected: Boolean,
    autoLabel: String,
    testTag: String,
    onSelect: (EngineId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = selected,
        onClick = { onSelect(engine) },
        label = { Text(engine?.displayName ?: autoLabel) },
        modifier = modifier.testTag(testTag),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
        ),
    )
}
