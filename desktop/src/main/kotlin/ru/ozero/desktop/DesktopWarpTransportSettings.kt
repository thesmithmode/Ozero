package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
        saveError = profileSaveError,
        warp = AppSettingsWarp(modifier),
        masque = AppSettingsMasque(modifier),
    )
}
