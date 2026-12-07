package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Desktop port of Android AutoModeSettingsScreen and AutoPriorityContent. */
@Composable
fun DesktopAutoModeSettingsScreen(
    priority: List<String>,
    manualEngineId: String?,
    autoStartAtLogin: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    onMove: (engineId: String, delta: Int) -> Unit,
    proxyChainEnabled: Boolean,
    onProxyChainEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Запуск при входе в систему",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = autoStartAtLogin,
                        onCheckedChange = onAutoStartToggle,
                        enabled = autoStartUnavailableReason == null || autoStartAtLogin,
                    )
                }
                Text(
                    text = autoStartError ?: autoStartUnavailableReason
                        ?: "После входа Ozero подключится через выбранный движок.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (autoStartError != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        if (manualEngineId != null) {
            item {
                Text(
                    text = "Сейчас выбран движок вручную. Auto-режим неактивен — изменения сохранятся, " +
                        "но применятся при возврате в Авто.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Порядок Auto-режима",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                Text(
                    text = "В Auto-режиме используются доступные движки в этом порядке.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                priority.forEachIndexed { index, id ->
                    val engine = DesktopEngineOption.entries.firstOrNull { it.name == id } ?: return@forEachIndexed
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${index + 1}. ${engine.displayName}",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onMove(id, -1) }, enabled = index > 0) {
                            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Выше")
                        }
                        IconButton(onClick = { onMove(id, 1) }, enabled = index < priority.lastIndex) {
                            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Ниже")
                        }
                    }
                }
            }
        }
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Цепочка ByeDPI → Sing-box",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = proxyChainEnabled, onCheckedChange = onProxyChainEnabledChange)
                }
                Text(
                    text = "При подключении Sing-box сначала запускается ByeDPI, затем Sing-box направляет " +
                        "proxy-трафик через локальный SOCKS ByeDPI.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
