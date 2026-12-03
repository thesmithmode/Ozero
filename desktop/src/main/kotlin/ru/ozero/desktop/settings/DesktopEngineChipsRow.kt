package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal const val DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG = "desktop-engine-chips-row"
internal const val DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX = "desktop-engine-chip-"

/** Desktop port of Android's EngineChipsRow; unavailable engine runtimes stay visible but disabled. */
@Composable
fun DesktopEngineChipsRow(
    selectedEngineId: String?,
    engineOrder: List<String>,
    enabledEngineIds: Set<String>,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier.testTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        item {
            FilterChip(
                selected = selectedEngineId == null,
                onClick = { onSelect(null) },
                label = { Text("Авто") },
                modifier = Modifier.testTag("${DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX}AUTO"),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
        items(
            (engineOrder + DesktopEngineOption.GFVPN.name)
                .distinct()
                .filter { id -> DesktopEngineOption.entries.any { it.name == id } },
            key = { it },
        ) { id ->
            val engine = DesktopEngineOption.entries.first { it.name == id }
            FilterChip(
                selected = selectedEngineId == id,
                onClick = { onSelect(id) },
                enabled = id in enabledEngineIds,
                label = { Text(engine.displayName) },
                modifier = Modifier.testTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX$id"),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
    }
}
