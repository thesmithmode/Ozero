package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.engines.masque.MasqueTransport

@Composable
fun DesktopMasqueSettingsScreen(
    registered: Boolean,
    transport: MasqueTransport,
    autoEnabled: Boolean,
    canClear: Boolean,
    active: Boolean,
    busy: Boolean,
    error: String?,
    onRegister: () -> Unit,
    onClear: () -> Unit,
    onTransport: (MasqueTransport) -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    var consent by remember { mutableStateOf(false) }
    var clearConfirmation by remember { mutableStateOf(false) }
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("WARP 2 (MASQUE)", style = MaterialTheme.typography.titleLarge)
        Text(
            "MASQUE создаёт учётную запись Cloudflare WARP и использует системный туннель Ozero для маршрутизации.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(if (registered) "Профиль зарегистрирован" else "Профиль не зарегистрирован")
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = { consent = true }, enabled = !busy && !registered && !active) {
            Text(if (busy) "Регистрация…" else "Зарегистрировать WARP")
        }
        OutlinedButton(
            onClick = { clearConfirmation = true },
            enabled = !busy && canClear && !active,
            colors = desktopSurfaceOutlinedButtonColors(),
        ) {
            Text("Удалить профиль")
        }
        HorizontalDivider()
        Text("Транспорт", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MasqueTransport.entries.forEach { option ->
                FilterChip(
                    selected = transport == option,
                    onClick = { onTransport(option) },
                    enabled = !busy && !active,
                    label = {
                        Text(
                            when (option) {
                                MasqueTransport.AUTO -> "Авто"
                                MasqueTransport.H3 -> "HTTP/3"
                                MasqueTransport.H2 -> "HTTP/2"
                            },
                        )
                    },
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Использовать в Auto-режиме", modifier = Modifier.weight(1f))
            Switch(checked = autoEnabled, onCheckedChange = onAutoEnabled, enabled = !busy && !active)
        }
    }
    if (consent) {
        AlertDialog(
            onDismissRequest = { consent = false },
            title = { Text("Регистрация MASQUE") },
            text = {
                Column {
                    Text("Для создания отдельного профиля WARP необходимо принять условия Cloudflare.")
                    TextButton(onClick = { openCloudflareTerms() }) { Text("Условия Cloudflare") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    consent = false
                    onRegister()
                }) { Text("Принять и зарегистрировать") }
            },
            dismissButton = { TextButton(onClick = { consent = false }) { Text("Отмена") } },
        )
    }
    if (clearConfirmation) {
        AlertDialog(
            onDismissRequest = { clearConfirmation = false },
            title = { Text("Удалить MASQUE-профиль?") },
            text = { Text("Сохранённые ключи и токен профиля будут удалены с этого устройства.") },
            confirmButton = {
                TextButton(onClick = {
                    clearConfirmation = false
                    onClear()
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { clearConfirmation = false }) { Text("Отмена") } },
        )
    }
}

private fun openCloudflareTerms() {
    runCatching {
        java.awt.Desktop.getDesktop().browse(java.net.URI("https://www.cloudflare.com/application/terms/"))
    }
}
