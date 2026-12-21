package ru.ozero.desktop.settings

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

internal const val DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG = "desktop-engine-chips-row"
internal const val DESKTOP_ENGINE_SCROLLBAR_TEST_TAG = "desktop-engine-scrollbar"
internal const val DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX = "desktop-engine-chip-"

/** Desktop port of Android's EngineChipsRow; capability checks happen when a chip is activated. */
@Composable
fun DesktopEngineChipsRow(
    selectedEngineId: String?,
    engineOrder: List<String>,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    val scroll = scrollState
    val engines = desktopManualEngineChipOrder(engineOrder)
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val chipCoordinates = remember { mutableStateMapOf<String?, LayoutCoordinates>() }
    LaunchedEffect(selectedEngineId, engines, scroll) {
        if (selectedEngineId != null && engines.none { it.name == selectedEngineId }) return@LaunchedEffect
        val (visible, chip) = snapshotFlow { viewport to chipCoordinates[selectedEngineId] }
            .first { (visible, chip) -> visible?.isAttached == true && chip?.isAttached == true }
        if (visible == null || chip == null) return@LaunchedEffect
        val left = chip.positionInRoot().x - visible.positionInRoot().x
        val right = left + chip.size.width
        val delta = when {
            left < 0f -> left
            right > visible.size.width -> right - visible.size.width
            else -> 0f
        }
        if (delta != 0f) scroll.scrollTo((scroll.value + delta.toInt()).coerceIn(0, scroll.maxValue))
    }
    Column(modifier) {
        Box(
            Modifier.fillMaxWidth().testTag(DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG)
                .onGloballyPositioned { viewport = it },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalChipScroll(scroll).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (engine in listOf(null) + engines) {
                    val id = engine?.name
                    FilterChip(
                        selected = selectedEngineId == id,
                        onClick = { onSelect(id) },
                        // Keep every engine discoverable and actionable. Home routes unsupported chips
                        // to their desktop capability/settings explanation without selecting them.
                        enabled = true,
                        label = { Text(engine?.displayName ?: desktopString("engine_chip_auto")) },
                        modifier = Modifier.testTag("$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX${id ?: "AUTO"}")
                            .onGloballyPositioned { chipCoordinates[id] = it },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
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

/** Let a vertical wheel reach offscreen chips, releasing it to the page at either end. */
internal fun Modifier.horizontalChipScroll(scroll: ScrollState): Modifier = this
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
    }
    .horizontalScroll(scroll)
