package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopSelection

@Composable
fun DesktopOperaSettingsScreen(
    region: String,
    selection: String,
    serverAddress: String?,
    autoEnabled: Boolean,
    saveError: String?,
    onAutoEnabledChange: (Boolean) -> Unit,
    onSave: (region: String, selection: String, serverAddress: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedRegion by remember(region) { mutableStateOf(region) }
    var selectedMode by remember(selection) { mutableStateOf(selection) }
    var addressText by remember(serverAddress) { mutableStateOf(serverAddress.orEmpty()) }
    var validationError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Opera Proxy", style = MaterialTheme.typography.titleLarge)
        Text(
            "Выберите регион и алгоритм. Для маршрутизации системного трафика укажите сервер из " +
                "формата Opera: hostname,IPv4:port. Адрес сервера будет исключён из VPN-маршрута.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Использовать в Auto-режиме")
            Switch(checked = autoEnabled, onCheckedChange = onAutoEnabledChange)
        }
        Text("Регион", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperaDesktopRegion.entries.forEach { option ->
                FilterChip(
                    selected = selectedRegion == option.name,
                    onClick = { selectedRegion = option.name },
                    label = { Text(option.displayNameRu()) },
                )
            }
        }
        Text("Выбор сервера", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperaDesktopSelection.entries.forEach { option ->
                FilterChip(
                    selected = selectedMode == option.name,
                    onClick = { selectedMode = option.name },
                    label = { Text(option.displayNameRu()) },
                )
            }
        }
        OutlinedTextField(
            value = addressText,
            onValueChange = {
                addressText = it
                validationError = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Закреплённый сервер") },
            placeholder = { Text("hostname,IPv4:port") },
            supportingText = { Text("Требуется для безопасного обхода VPN-маршрута.") },
            singleLine = true,
        )
        (validationError ?: saveError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            onClick = {
                val address = addressText.trim().takeIf(String::isNotEmpty)
                val valid = address == null ||
                    runCatching {
                        ru.ozero.desktop.engines.opera.OperaDesktopConfig.parse(
                            org.json.JSONObject().put("serverAddress", address).toString(),
                        )
                    }.isSuccess
                if (!valid) {
                    validationError = "Проверьте формат hostname,IPv4:port и диапазон порта."
                } else {
                    onSave(selectedRegion, selectedMode, address)
                }
            },
        ) {
            Text("Сохранить")
        }
    }
}

private fun OperaDesktopRegion.displayNameRu(): String = when (this) {
    OperaDesktopRegion.EU -> "Европа"
    OperaDesktopRegion.AS -> "Азия"
    OperaDesktopRegion.AM -> "Америка"
}

private fun OperaDesktopSelection.displayNameRu(): String = when (this) {
    OperaDesktopSelection.FIRST -> "Первый доступный"
    OperaDesktopSelection.RANDOM -> "Случайный"
    OperaDesktopSelection.FASTEST -> "Самый быстрый"
}
