package ru.ozero.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ru.ozero.app.R
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.enginescore.EngineId

@Composable
fun EngineChipsRow(
    selectedEngine: EngineId?,
    engineOrder: List<EngineId>,
    onSelect: (EngineId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val autoLabel = stringResource(R.string.engine_chip_auto)
    val visibleSelection = visibleTransportEngine(selectedEngine)
    LazyRow(
        modifier = modifier.testTag(MainScreenTestTags.ENGINE_CHIPS_ROW),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        item {
            EngineChip(
                null,
                selectedEngine == null,
                autoLabel,
                "${MainScreenTestTags.ENGINE_CHIP_PREFIX}AUTO",
                onSelect,
            )
        }
        items(visibleTransportOrder(engineOrder), key = { it.name }) { engine ->
            EngineChip(
                engine, visibleSelection == engine, autoLabel,
                "${MainScreenTestTags.ENGINE_CHIP_PREFIX}${engine.name}",
                { choice -> onSelect(selectedTransportEngine(choice, selectedEngine)) },
            )
        }
    }
}
