package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsEditor
import ru.ozero.desktop.vpn.core.DesktopVpnController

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
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("ByeDPI", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            text = when (state) {
                DesktopVpnController.State.STOPPED -> "Отключено"
                DesktopVpnController.State.STARTING -> "Подключение…"
                DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Проверка подключения…"
                DesktopVpnController.State.VERIFIED -> "Подключено"
                DesktopVpnController.State.STOPPING -> "Отключение…"
                DesktopVpnController.State.FAILED -> "Ошибка соединения"
            },
            color = OzeroDesktopPalette.Aqua,
            style = MaterialTheme.typography.titleMedium,
        )
        if (!available) InfoCard(unavailableReason)
        failure?.takeIf(String::isNotBlank)?.let { InfoCard(it) }
        InfoCard(
            "ByeDPI запускается через системный туннель. " +
                "Цепочку с Sing-box можно включить в настройках Auto-режима.",
        )
        DesktopByeDpiSettingsEditor(
            settings = settings,
            error = settingsError,
            enabled = settingsEditable,
            onSave = onSaveSettings,
        )
        if (state == DesktopVpnController.State.STOPPED) {
            Button(
                onClick = onConnect,
                enabled = available && !operationPending,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (operationPending) "Подготовка…" else "Подключить ByeDPI")
            }
        } else {
            OutlinedButton(
                onClick = onDisconnect,
                enabled = !operationPending,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (operationPending) "Остановка…" else "Отключить ByeDPI")
            }
        }
    }
}
