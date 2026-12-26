package ru.ozero.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueTransportSelector
import ru.ozero.app.ui.settings.engines.WarpHeader
import ru.ozero.app.ui.settings.engines.WARP_MASQUE_TRANSPORT_LABEL
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.desktopString

/** Opening a transport's profile must never start a VPN or take the user out of Auto mode. */
@Composable
internal fun DesktopAppState.AppSettingsWarpTransports(modifier: Modifier) {
    val selected = userPreferences.manualEngineId
    var showMasque by remember(settingsDestination) {
        mutableStateOf(settingsDestination == SettingsDestination.Masque || selected == DesktopEngineOption.MASQUE.name)
    }
    val target = if (showMasque) DesktopEngineOption.MASQUE else DesktopEngineOption.WARP
    val controls: @Composable () -> Unit = {
        WarpMasqueTransportSelector(
            selected = if (showMasque) WarpMasqueChoice.MASQUE else WarpMasqueChoice.WARP,
            warpLabel = "WARP",
            masqueLabel = WARP_MASQUE_TRANSPORT_LABEL,
            applyLabel = desktopString("strategy_test_apply"),
            applyVisible = true,
            applyEnabled = selected != target.name && activeEngineId == null &&
                !autoConnectPending &&
                !masqueBusy &&
                !warpRegistrationInProgress &&
                !desktopBackupBusy,
            onSelect = { showMasque = it == WarpMasqueChoice.MASQUE },
            onApply = { selectManualEngine(target.name) },
        )
        profileSaveError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
        }
    }
    if (showMasque) {
        Column(modifier) {
            WarpHeader(
                title = desktopString("warp_settings_title"),
                backLabel = desktopString("settings_back"),
                infoLabel = desktopString("warp_info_button"),
                onBack = navigationState::back,
                onInfo = null,
            )
            controls()
            AppSettingsMasque(Modifier.weight(1f))
        }
    } else {
        AppSettingsWarp(modifier, controls)
    }
}
