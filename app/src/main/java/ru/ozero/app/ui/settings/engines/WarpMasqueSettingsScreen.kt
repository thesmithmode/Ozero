package ru.ozero.app.ui.settings.engines

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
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
    val currentEngine = (state as? ru.ozero.app.ui.settings.SettingsUiState.Content)?.model?.warpTransport
    val initialChoice = when (currentEngine) {
        EngineId.MASQUE -> WarpMasqueChoice.MASQUE
        EngineId.WARP -> WarpMasqueChoice.WARP
        else -> if (initialMasque) WarpMasqueChoice.MASQUE else WarpMasqueChoice.WARP
    }
    WarpMasqueSettingsContent(
        savedChoice = initialChoice,
        applyLabel = stringResource(R.string.strategy_test_apply),
        applyAllowed = currentEngine != null,
        onApply = { choice ->
            settingsViewModel.onWarpTransportSelect(
                if (choice == WarpMasqueChoice.MASQUE) EngineId.MASQUE else EngineId.WARP,
            )
        },
        warp = { controls ->
            WarpEngineSettingsScreen(onBack = onBack, viewModel = warpViewModel, contentHeader = controls)
        },
        masque = { controls ->
            MasqueSettingsScreen(
                onBack = onBack,
                viewModel = masqueViewModel,
                contentHeader = controls,
                titleRes = R.string.settings_warp_title,
            )
        },
    )
}
