package ru.ozero.app.ui.settings.engines

import androidx.compose.runtime.Composable
import ru.ozero.app.R

internal fun transportFixture(choice: WarpMasqueChoice) = WarpTransportState(choice, "Apply", false, {}, {}, null)

@Composable
internal fun WarpEngineSettingsScreen(
    onBack: () -> Unit,
    viewModel: WarpEngineSettingsViewModel,
    transport: WarpTransportState? = null,
) {
    WarpProfileScreen(androidWarpProfile(onBack, viewModel), transport)
}

@Composable
internal fun MasqueSettingsScreen(
    onBack: () -> Unit,
    viewModel: MasqueSettingsViewModel,
    transport: WarpTransportState? = null,
    titleRes: Int = R.string.masque_title,
) {
    MasqueScreenContent(androidMasqueProfile(onBack, viewModel, titleRes), transport)
}
