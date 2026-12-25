package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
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
        Row(
            Modifier.fillMaxWidth().testTag("warp_transport").padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = !showMasque,
                onClick = { showMasque = false },
                label = { Text("AmneziaWG") },
                modifier = Modifier.testTag("warp_transport_awg"),
            )
            FilterChip(
                selected = showMasque,
                onClick = { showMasque = true },
                label = { Text("MASQUE") },
                modifier = Modifier.testTag("warp_transport_masque"),
            )
            if (selected != target.name) {
                TextButton(
                    enabled = activeEngineId == null &&
                        !autoConnectPending &&
                        !masqueBusy &&
                        !warpRegistrationInProgress &&
                        !desktopBackupBusy,
                    onClick = { selectManualEngine(target.name) },
                    modifier = Modifier.testTag("warp_transport_apply"),
                ) {
                    Text(desktopString("strategy_test_apply"))
                }
            }
        }
        profileSaveError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
        }
    }
    if (showMasque) {
        Column(modifier) {
            DesktopHeader(desktopString("warp_settings_title"), navigationState::back)
            controls()
            AppSettingsMasque(Modifier.weight(1f))
        }
    } else {
        AppSettingsWarp(modifier, controls)
    }
}
