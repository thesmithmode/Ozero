package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsEditor
import ru.ozero.desktop.vpn.core.DesktopVpnController

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun ByeDpiDesktopSettingsScreen(
    modifier: Modifier = Modifier,
    available: Boolean,
    unavailableReason: String,
    state: DesktopVpnController.State,
    failure: String?,
    operationPending: Boolean,
    settings: DesktopByeDpiSettings,
    settingsError: String?,
    settingsEditable: Boolean,
    onSaveSettings: (DesktopByeDpiSettings) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    presentation: ByeDpiConnectionPresentation = ByeDpiConnectionPresentation(),
    onOpenStrategy: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    DesktopByeDpiSettingsEditor(
        settings = settings,
        error = settingsError,
        enabled = settingsEditable,
        onSave = onSaveSettings,
        modifier = modifier,
        onStrategy = onOpenStrategy,
        onBack = onBack,
    )
}
