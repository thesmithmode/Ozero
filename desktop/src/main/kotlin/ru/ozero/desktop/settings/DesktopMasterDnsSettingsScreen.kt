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

@Composable
fun DesktopMasterDnsSettingsScreen(
    configToml: String,
    resolvers: List<String>,
    autoEnabled: Boolean,
    error: String?,
    onSave: (String, List<String>) -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var toml by remember(configToml) { mutableStateOf(configToml) }
    var resolverText by remember(resolvers) { mutableStateOf(resolvers.joinToString("\n")) }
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
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Использовать в Auto-режиме")
            Switch(checked = autoEnabled, onCheckedChange = onAutoEnabled)
        }
        OutlinedTextField(
            value = toml,
            onValueChange = { toml = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Клиентский TOML") },
            minLines = 8,
        )
        OutlinedTextField(
            value = resolverText,
            onValueChange = { resolverText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Upstream resolvers") },
            supportingText = { Text("Один адрес на строку; используемые resolver endpoints исключаются из VPN-маршрута.") },
            minLines = 3,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = {
            onSave(toml, resolverText.split('\n').map(String::trim).filter(String::isNotEmpty))
        }) {
            Text("Сохранить")
        }
    }
}
