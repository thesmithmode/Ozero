package ru.ozero.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.WarpHeader
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.app.ui.settings.engines.WarpMasqueSettingsContent
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.desktopString

/** Opening a transport's profile must never start a VPN or take the user out of Auto mode. */
@Composable
internal fun DesktopAppState.AppSettingsWarpTransports(modifier: Modifier) {
    val selected = userPreferences.warpTransportId
    WarpMasqueSettingsContent(
        savedChoice = if (selected == DesktopEngineOption.MASQUE.name) {
            WarpMasqueChoice.MASQUE
        } else {
            WarpMasqueChoice.WARP
        },
        applyLabel = desktopString("strategy_test_apply"),
        applyAllowed = !desktopBackupBusy,
        onApply = { choice ->
            val target = if (choice == WarpMasqueChoice.MASQUE) DesktopEngineOption.MASQUE else DesktopEngineOption.WARP
            savePreferenceChange(
                userPreferences.copy(warpTransportId = target.name),
                "Не удалось сохранить выбранный движок в настройках ПК.",
            )
        },
        controlsSuffix = {
            profileSaveError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
            }
        },
        warp = { controls -> AppSettingsWarp(modifier, controls) },
        masque = { controls ->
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
        },
    )
}
