package ru.ozero.desktop.settings

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal const val DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG = "desktop-engine-chips-row"
internal const val DESKTOP_ENGINE_SCROLLBAR_TEST_TAG = "desktop-engine-scrollbar"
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
    val scroll = rememberLazyListState()
    val engines = (engineOrder + DesktopEngineOption.GFVPN.name)
        .distinct()
        .mapNotNull { id -> DesktopEngineOption.entries.firstOrNull { it.name == id } }
    Column(modifier) {
        LazyRow(
            state = scroll,
            modifier = Modifier.fillMaxWidth().testTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
                .pointerInput(scroll) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type != PointerEventType.Scroll) continue
                            val change = event.changes.firstOrNull() ?: continue
                            val delta = change.scrollDelta
                            if (delta.x == 0f && scroll.dispatchRawDelta(delta.y * 40.dp.toPx()) != 0f) {
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                },
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(listOf(null) + engines, key = { it?.name ?: "AUTO" }) { engine ->
                val id = engine?.name
                FilterChip(
                    selected = selectedEngineId == id,
                    onClick = { onSelect(id) },
                    enabled = id == null || id in enabledEngineIds,
                    label = { Text(engine?.displayName ?: "Авто") },
                    modifier = Modifier.testTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX${id ?: "AUTO"}"),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                )
            }
        }
        HorizontalScrollbar(
            adapter = rememberScrollbarAdapter(scroll),
            modifier = Modifier.fillMaxWidth().testTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG),
            style = LocalScrollbarStyle.current.copy(
                unhoverColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                hoverColor = MaterialTheme.colorScheme.primary,
            ),
        )
    }
}
