package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.enginescore.EngineId

/** One settings destination with separate AWG and MASQUE profiles behind the transport selector. */
@Composable
fun WarpMasqueSettingsScreen(
    onBack: () -> Unit,
    initialMasque: Boolean = false,
    warpViewModel: WarpEngineSettingsViewModel = hiltViewModel(),
    masqueViewModel: MasqueSettingsViewModel = hiltViewModel(),
    settingsViewModel: ru.ozero.app.ui.settings.SettingsViewModel = hiltViewModel(),
) {
    val state by settingsViewModel.uiState.collectAsStateWithLifecycle()
    val currentEngine = (state as? ru.ozero.app.ui.settings.SettingsUiState.Content)?.model?.manualEngine
    val initialChoice = when (currentEngine) {
        EngineId.MASQUE -> WarpMasqueChoice.MASQUE
        EngineId.WARP -> WarpMasqueChoice.WARP
        else -> if (initialMasque) WarpMasqueChoice.MASQUE else WarpMasqueChoice.WARP
    }
    var selected by rememberSaveable(initialMasque, currentEngine?.name) { mutableStateOf(initialChoice) }
    val target = if (selected == WarpMasqueChoice.MASQUE) EngineId.MASQUE else EngineId.WARP
    val controls: @Composable () -> Unit = {
        WarpMasqueTransportSelector(
            selected = selected,
            warpLabel = stringResource(R.string.warp_section_awg),
            masqueLabel = WARP_MASQUE_TRANSPORT_LABEL,
            applyLabel = stringResource(R.string.strategy_test_apply),
            applyVisible = currentEngine != target,
            applyEnabled = true,
            onSelect = { selected = it },
            onApply = { settingsViewModel.onManualEngineSelect(target) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    if (selected == WarpMasqueChoice.MASQUE) {
        MasqueSettingsScreen(
            onBack = onBack,
            viewModel = masqueViewModel,
            contentHeader = controls,
            titleRes = R.string.settings_warp_title,
        )
    } else {
        WarpEngineSettingsScreen(onBack = onBack, viewModel = warpViewModel, contentHeader = controls)
    }
}
