package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsEditor
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal data class ByeDpiConnectionPresentation(
    val sharedPolicy: Boolean = false,
    val unconfirmed: Boolean = false,
)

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
        failure?.takeIf(String::isNotBlank)?.let { InfoCard(it) }
        if (onOpenStrategy != null) {
            OutlinedButton(
                onClick = onOpenStrategy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(ru.ozero.desktop.settings.desktopString("strategy_test_open"))
            }
        }
        DesktopByeDpiSettingsEditor(
            settings = settings,
            error = settingsError,
            enabled = settingsEditable,
            onSave = onSaveSettings,
        )
        Text(
            text = when (state) {
                DesktopVpnController.State.STOPPED -> "Отключено"
                DesktopVpnController.State.STARTING -> "Подключение…"
                DesktopVpnController.State.ACTIVE_UNVERIFIED -> if (presentation.unconfirmed && !operationPending) {
                    "Доступ в интернет не подтверждён"
                } else {
                    "Проверка подключения…"
                }
                DesktopVpnController.State.VERIFIED -> LocalDesktopSessionStatus.current ?: "Подключено"
                DesktopVpnController.State.STOPPING -> "Отключение…"
                DesktopVpnController.State.FAILED -> "Ошибка соединения"
            },
            color = OzeroDesktopPalette.Aqua,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            "ByeDPI запускается через системный туннель. " +
                "Цепочку с Sing-box можно включить в настройках Auto-режима.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (presentation.sharedPolicy) {
            InfoCard(SHARED_POLICY_ENGINE_MESSAGE)
        } else if (state == DesktopVpnController.State.STOPPED) {
            Button(
                onClick = onConnect,
                enabled = available && !operationPending,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (operationPending) "Подготовка…" else "Подключить ByeDPI")
            }
        } else {
            OutlinedButton(
                onClick = onDisconnect,
                enabled = !operationPending,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (operationPending) "Остановка…" else "Отключить ByeDPI")
            }
        }
    }
}
