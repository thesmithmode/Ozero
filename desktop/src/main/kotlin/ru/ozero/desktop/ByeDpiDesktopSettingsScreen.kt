package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!available) InfoCard(unavailableReason)
        DesktopByeDpiSettingsEditor(
            settings = settings,
            error = settingsError,
            enabled = settingsEditable,
            onSave = onSaveSettings,
        )
        if (onOpenStrategy != null) {
            Button(
                onClick = onOpenStrategy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(ru.ozero.desktop.settings.desktopString("strategy_test_open"))
            }
            Text(
                ru.ozero.desktop.settings.desktopString("strategy_test_summary"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
