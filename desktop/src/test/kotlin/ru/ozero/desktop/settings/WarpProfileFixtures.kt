package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.settings.engines.MasqueScreenContent
import ru.ozero.app.ui.settings.engines.WarpProfileScreen
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

@Composable
internal fun WarpProfileSettingsScreen(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    profiles: List<DesktopWarpProfileSlot>,
    selectedProfileId: String?,
    importError: String?,
    importSuccessCount: Int = 0,
    connectionSnapshot: DesktopWarpConnection.Snapshot,
    registrationInProgress: Boolean,
    registrationProgress: String?,
    registrationCurrent: Int,
    registrationTotal: Int,
    cooldownRemainingMs: Long,
    actions: WarpProfileActions,
    onBack: () -> Unit = {},
) {
    WarpProfileScreen(
        desktopWarpProfile(
            modifier, scrollState, profiles, selectedProfileId, importError, importSuccessCount, connectionSnapshot,
            registrationInProgress, registrationProgress, registrationCurrent, registrationTotal, cooldownRemainingMs,
            actions, onBack,
        ),
    )
}

@Composable
internal fun DesktopMasqueSettingsScreen(
    registered: Boolean,
    transport: MasqueTransport,
    autoEnabled: Boolean,
    canClear: Boolean,
    active: Boolean,
    busy: Boolean,
    error: String?,
    onRegister: () -> Unit,
    onClear: () -> Unit,
    onTransport: (MasqueTransport) -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    MasqueScreenContent(
        desktopMasqueProfile(
            registered, transport, autoEnabled, canClear, active, busy, error, onRegister, onClear, onTransport,
            onAutoEnabled, {}, modifier, scrollState,
        ),
    )
}
