package ru.ozero.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.components.visibleTransportOrder
import ru.ozero.enginescore.EngineId

@Composable
fun AutoModeSettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    val model = (state as? SettingsUiState.Content)?.model
    SharedAutoModeScreen(
        title = stringResource(R.string.auto_mode_screen_title),
        backDescription = stringResource(R.string.settings_back),
        onBack = onBack,
        priority = model?.engineAutoPriority?.let { visibleTransportOrder(it.filter { engine -> !engine.isStub }) },
        id = { engine: EngineId -> engine.name },
        name = { engine -> engine.displayName },
        onMove = { engine, delta ->
            model?.let { viewModel.onMoveAutoPriority(it.engineAutoPriority, engine, delta) }
        },
        warning = if (model?.manualEngine != null) stringResource(R.string.auto_mode_inactive_warning) else null,
        summary = stringResource(R.string.settings_auto_priority_summary),
        up = stringResource(R.string.settings_auto_priority_move_up),
        down = stringResource(R.string.settings_auto_priority_move_down),
    )
}
