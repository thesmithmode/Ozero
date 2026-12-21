package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.vpn.core.DesktopVpnController

@Composable
fun DesktopMasterDnsSettingsScreen(
    configToml: String,
    resolvers: List<String>,
    autoEnabled: Boolean,
    error: String?,
    state: DesktopVpnController.State,
    operationPending: Boolean,
    onSave: (String, List<String>) -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    showTitle: Boolean = true,
) {
    var toml by remember(configToml) { mutableStateOf(configToml) }
    var resolverText by remember(resolvers) { mutableStateOf(resolvers.joinToString("\n")) }
    val configured = configToml.isNotBlank() && resolvers.isNotEmpty()
    val unsavedChanges = toml != configToml ||
        resolverText.split('\n').map(String::trim).filter(String::isNotEmpty) != resolvers
    val editingEnabled = state == DesktopVpnController.State.STOPPED && !operationPending
    val connectionPresentation = desktopMasterDnsConnectionPresentation(state, LocalDesktopSessionStatus.current)
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (showTitle) Text("MasterDNS", style = MaterialTheme.typography.titleLarge)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Подключение", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Укажите конфигурацию уже развёрнутого сервера. На ПК можно сохранить и запустить " +
                        "клиент MasterDNS через Ozero; развёртывание сервера по SSH пока не поддерживается.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = connectionPresentation.status,
                    color = if (state == DesktopVpnController.State.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                when (connectionPresentation.action) {
                    DesktopMasterDnsConnectionAction.CONNECT -> {
                        Button(
                            onClick = onConnect,
                            enabled = configured && !unsavedChanges && !operationPending,
                        ) {
                            Text(connectionPresentation.actionLabel)
                        }
                    }
                    DesktopMasterDnsConnectionAction.DISCONNECT -> {
                        OutlinedButton(
                            onClick = onDisconnect,
                            enabled = !operationPending,
                            colors = desktopSurfaceOutlinedButtonColors(),
                        ) {
                            Text(connectionPresentation.actionLabel)
                        }
                    }
                    DesktopMasterDnsConnectionAction.NONE -> {
                        OutlinedButton(onClick = {}, enabled = false) {
                            Text(connectionPresentation.actionLabel)
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Использовать в Auto-режиме", modifier = Modifier.weight(1f))
                    Switch(checked = autoEnabled, onCheckedChange = onAutoEnabled, enabled = editingEnabled)
                }
            }
        }
        Text("Настройки клиента", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = toml,
            onValueChange = { toml = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Содержимое client_config.toml") },
            minLines = 6,
            enabled = editingEnabled,
        )
        OutlinedTextField(
            value = resolverText,
            onValueChange = { resolverText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("DNS-резолверы (по одному на строку)") },
            supportingText = {
                Text("Один адрес на строку; адреса резолверов исключаются из маршрута VPN.")
            },
            minLines = 4,
            enabled = editingEnabled,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (unsavedChanges) {
            Text("Сохраните изменения перед подключением.", style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = {
            onSave(toml, resolverText.split('\n').map(String::trim).filter(String::isNotEmpty))
        }, enabled = editingEnabled && unsavedChanges) {
            Text("Сохранить конфигурацию")
        }
    }
}
