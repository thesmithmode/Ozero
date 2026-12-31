package ru.ozero.desktop.settings

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import ru.ozero.app.ui.components.EngineChip

internal const val DESKTOP_ENGINE_CHIPS_GROUP_TEST_TAG = "desktop-engine-chips-group"
internal const val DESKTOP_ENGINE_CHIPS_ROW_TEST_TAG = "desktop-engine-chips-row"
internal const val DESKTOP_ENGINE_SCROLLBAR_TEST_TAG = "desktop-engine-scrollbar"
internal const val DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX = "desktop-engine-chip-"

private val EngineScrollStep = 40.dp

@Composable
fun DesktopEngineChipsRow(
    selectedEngineId: String?,
    engineOrder: List<String>,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    showScrollbar: Boolean = true,
    thinScrollbar: Boolean = false,
) {
    val scroll = scrollState
    val selectedChoice = desktopVisibleEngineId(selectedEngineId)
    val engines = desktopManualEngineChipOrder(engineOrder)
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // Coordinates from the previous order may still be attached before the next layout pass.
    val chipCoordinates = remember(engines) { mutableStateMapOf<String?, LayoutCoordinates>() }
    if (selectedChoice == null) {
        LaunchedEffect(engines, scroll) { scroll.scrollTo(0) }
    } else {
        val direction = LocalLayoutDirection.current
        val width = scroll.viewportSize
        LaunchedEffect(selectedChoice, engines, scroll, direction, width) {
            if (width == 0 || engines.none { it.name == selectedChoice }) return@LaunchedEffect
            val (visible, chip) = snapshotFlow { viewport to chipCoordinates[selectedChoice] }
                .first { (visible, chip) -> visible?.isAttached == true && chip?.isAttached == true }
            if (visible == null || chip == null) return@LaunchedEffect
            val delta = chipRevealDelta(visible, chip, direction)
            if (delta != 0) scroll.scrollTo((scroll.value + delta).coerceIn(0, scroll.maxValue))
        }
    }
    Column(modifier.testTag(DESKTOP_ENGINE_CHIPS_GROUP_TEST_TAG)) {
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
                    EngineChip(
                        engine = engine,
                        selected = selectedChoice == id,
                        autoLabel = desktopString("engine_chip_auto"),
                        testTag = "$DESKTOP_ENGINE_CHIP_TEST_TAG_PREFIX${id ?: "AUTO"}",
                        onSelect = { onSelect(desktopEngineForSelection(it?.name, selectedEngineId)) },
                        modifier = Modifier.onGloballyPositioned { chipCoordinates[id] = it },
                    )
                }
            }
        }
        if (showScrollbar) {
            Spacer(Modifier.height(2.dp))
            DesktopEngineScrollbar(scroll, thin = thinScrollbar)
        }
    }
}

private fun chipRevealDelta(viewport: LayoutCoordinates, chip: LayoutCoordinates, direction: LayoutDirection): Int {
    val left = chip.positionInRoot().x - viewport.positionInRoot().x
    val right = left + chip.size.width
    val offset = when {
        left < 0f -> left
        right > viewport.size.width -> right - viewport.size.width
        else -> 0f
    }
    return if (direction == LayoutDirection.Rtl) -offset.toInt() else offset.toInt()
}

@Composable
internal fun DesktopEngineScrollbar(scroll: ScrollState, modifier: Modifier = Modifier, thin: Boolean = false) {
    val scope = rememberCoroutineScope()
    val step = with(LocalDensity.current) { EngineScrollStep.roundToPx() }
    val right = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -step else step
    var focused by remember { mutableStateOf(false) }
    HorizontalScrollbar(
        adapter = rememberScrollbarAdapter(scroll),
        modifier = modifier.fillMaxWidth().testTag(DESKTOP_ENGINE_SCROLLBAR_TEST_TAG)
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val target = when (event.key) {
                    Key.DirectionRight -> scroll.value + right
                    Key.DirectionLeft -> scroll.value - right
                    Key.MoveHome -> 0
                    Key.MoveEnd -> scroll.maxValue
                    else -> return@onKeyEvent false
                }
                scope.launch { scroll.scrollTo(target.coerceIn(0, scroll.maxValue)) }
                true
            }
            .onFocusChanged { focused = it.isFocused }
            .focusable(enabled = scroll.maxValue > 0),
        style = LocalScrollbarStyle.current.copy(
            thickness = if (thin) 4.dp else LocalScrollbarStyle.current.thickness,
            unhoverColor = if (focused) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
            },
            hoverColor = MaterialTheme.colorScheme.primary,
        ),
    )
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
                if (delta.x == 0f && scroll.dispatchRawDelta(delta.y * EngineScrollStep.toPx()) != 0f) {
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }
    .horizontalScroll(scroll)
