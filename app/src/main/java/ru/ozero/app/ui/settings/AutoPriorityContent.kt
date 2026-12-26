package ru.ozero.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import ru.ozero.app.R
import ru.ozero.app.ui.components.visibleTransportOrder
import ru.ozero.enginescore.EngineId

@Composable
internal fun AutoPriorityContent(
    priority: List<EngineId>,
    onMove: (EngineId, Int) -> Unit,
    showHeader: Boolean = true,
) {
    AutoPriorityRows(
        items = visibleTransportOrder(priority.filter { !it.isStub }),
        id = { it.name },
        name = { it.displayName },
        onMove = onMove,
        header = if (showHeader) stringResource(R.string.settings_auto_priority_title) else null,
        summary = stringResource(R.string.settings_auto_priority_summary),
        up = stringResource(R.string.settings_auto_priority_move_up),
        down = stringResource(R.string.settings_auto_priority_move_down),
    )
}
