package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
    anotherSessionActive: Boolean,
    onSave: (String, List<String>) -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var toml by remember(configToml) { mutableStateOf(configToml) }
    var resolverText by remember(resolvers) { mutableStateOf(resolvers.joinToString("\n")) }
    val configured = configToml.isNotBlank() && resolvers.isNotEmpty()
    val unsavedChanges = toml != configToml ||
        resolverText.split('\n').map(String::trim).filter(String::isNotEmpty) != resolvers
    val editingEnabled = state == DesktopVpnController.State.STOPPED && !operationPending
    val connectionPresentation = desktopMasterDnsConnectionPresentation(state)
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("MasterDNS", style = MaterialTheme.typography.titleLarge)
        Text(
            "Вставьте клиентский TOML и upstream resolvers. Desktop запускает встроенный клиент, " +
                "а системный туннель Ozero маршрутизирует трафик через его SOCKS endpoint.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = connectionPresentation.status,
            color = if (state == DesktopVpnController.State.FAILED) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            },
            style = MaterialTheme.typography.titleMedium,
        )
        if (anotherSessionActive && state == DesktopVpnController.State.STOPPED) {
            Text("Сначала отключите другой VPN-сеанс.", color = MaterialTheme.colorScheme.error)
        }
        when (connectionPresentation.action) {
            DesktopMasterDnsConnectionAction.CONNECT -> {
                Button(
                    onClick = onConnect,
                    enabled = configured && !unsavedChanges && !anotherSessionActive && !operationPending,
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
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Использовать в Auto-режиме")
            Switch(checked = autoEnabled, onCheckedChange = onAutoEnabled, enabled = editingEnabled)
        }
        OutlinedTextField(
            value = toml,
            onValueChange = { toml = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Клиентский TOML") },
            minLines = 8,
            enabled = editingEnabled,
        )
        OutlinedTextField(
            value = resolverText,
            onValueChange = { resolverText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Upstream resolvers") },
            supportingText = {
                Text("Один адрес на строку; используемые resolver endpoints исключаются из VPN-маршрута.")
            },
            minLines = 3,
            enabled = editingEnabled,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (unsavedChanges) {
            Text("Сохраните изменения перед подключением.", style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = {
            onSave(toml, resolverText.split('\n').map(String::trim).filter(String::isNotEmpty))
        }, enabled = editingEnabled && unsavedChanges) {
            Text("Сохранить")
        }
    }
}
