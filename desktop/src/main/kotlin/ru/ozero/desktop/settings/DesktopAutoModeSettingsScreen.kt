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
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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

/** Desktop port of Android AutoModeSettingsScreen and AutoPriorityContent. */
@Composable
fun DesktopAutoModeSettingsScreen(
    priority: List<String>,
    manualEngineId: String?,
    onMove: (engineId: String, delta: Int) -> Unit,
    proxyChainEnabled: Boolean,
    onProxyChainEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    urNetworkTermsAccepted: Boolean = false,
    onEnableUrNetworkAuto: (() -> Boolean)? = null,
    saveError: String? = null,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        if (saveError != null) {
            item {
                Text(
                    text = saveError,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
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
        val urIndex = priority.indexOf(DesktopEngineOption.URNETWORK.name)
        val warpIndex = priority.indexOf(DesktopEngineOption.WARP.name)
        if (warpIndex >= 0 && onEnableUrNetworkAuto != null) {
            item {
                UrnetworkAutoFallback(
                    inPriority = urIndex >= 0,
                    afterWarp = urIndex > warpIndex,
                    autoSelected = manualEngineId == null,
                    termsAccepted = urNetworkTermsAccepted,
                    enableAuto = onEnableUrNetworkAuto,
                )
            }
        }
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Text(
                    text = "Ozero пробует движки в этом порядке. Первый рабочий — активен.",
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
                    text = "По умолчанию ByeDPI работает отдельно. Если включить цепочку, при подключении " +
                        "Sing-box сначала запускается ByeDPI, затем Sing-box направляет proxy-трафик через " +
                        "локальный SOCKS ByeDPI.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun UrnetworkAutoFallback(
    inPriority: Boolean,
    afterWarp: Boolean,
    autoSelected: Boolean,
    termsAccepted: Boolean,
    enableAuto: () -> Boolean,
) {
    var showTerms by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("URnetwork как резерв для WARP", style = MaterialTheme.typography.titleMedium)
        Text(
            when {
                !inPriority ->
                    "При добавлении URnetwork включится режим Авто " +
                        "для следующего подключения. Порядок остальных движков сохранится."
                !afterWarp -> "Чтобы сначала пробовать WARP, переместите его выше URnetwork в списке."
                !termsAccepted ->
                    "Без согласия с условиями Auto пропускает URnetwork. " +
                        "После принятия условий для следующего подключения будет выбран режим Авто. " +
                        "Доступность зависит от сети."
                !autoSelected -> "Условия приняты. Выберите Авто для следующего подключения."
                else ->
                    "Если WARP не запустится и завершит очистку, Авто сможет попробовать URnetwork " +
                        "в порядке списка. Доступность зависит от сети."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        val warpFallbackIncomplete = afterWarp && (!termsAccepted || !autoSelected)
        if (!inPriority || warpFallbackIncomplete) {
            Button(
                onClick = {
                    if (termsAccepted) saveFailed = !enableAuto() else showTerms = true
                },
            ) {
                Text(
                    when {
                        !inPriority -> "Добавить URnetwork после WARP"
                        termsAccepted -> "Выбрать Авто"
                        else -> "Условия URnetwork и выбор Авто"
                    },
                )
            }
            if (saveFailed) Text("Не удалось сохранить режим Авто.", color = MaterialTheme.colorScheme.error)
            if (showTerms && !termsAccepted) {
                UrnetworkTermsDialog(enableAuto, onDismiss = { showTerms = false })
            }
        }
    }
}
