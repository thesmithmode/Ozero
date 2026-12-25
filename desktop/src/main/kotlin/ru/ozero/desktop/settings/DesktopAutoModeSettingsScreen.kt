package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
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
import ru.ozero.app.ui.settings.AutoModeWarning
import ru.ozero.app.ui.settings.AutoPriorityRows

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
            item { AutoModeWarning(desktopString("auto_mode_inactive_warning")) }
        }
        item {
            AutoPriorityRows(
                items = priority.filter { it in DESKTOP_SELECTABLE_ENGINE_IDS }.distinctBy(::desktopVisibleEngineId),
                visible = { it in DESKTOP_SELECTABLE_ENGINE_IDS },
                id = { it },
                name = { DesktopEngineOption.valueOf(desktopVisibleEngineId(it) ?: it).displayName },
                onMove = onMove,
                header = null,
                summary = desktopString("settings_auto_priority_summary"),
                up = desktopString("settings_auto_priority_move_up"),
                down = desktopString("settings_auto_priority_move_down"),
            )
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
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = desktopString("desktop_auto_chain_title"),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = proxyChainEnabled, onCheckedChange = onProxyChainEnabledChange)
                }
                Text(
                    text = desktopString("desktop_auto_chain_summary"),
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
        Text(desktopString("desktop_auto_urnetwork_title"), style = MaterialTheme.typography.titleMedium)
        Text(
            when {
                !inPriority ->
                    desktopString("desktop_auto_urnetwork_add_hint")
                !afterWarp -> desktopString("desktop_auto_urnetwork_order_hint")
                !termsAccepted ->
                    desktopString("desktop_auto_urnetwork_terms_hint")
                !autoSelected -> desktopString("desktop_auto_urnetwork_auto_hint")
                else ->
                    desktopString("desktop_auto_urnetwork_ready_hint")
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
                        !inPriority -> desktopString("desktop_auto_urnetwork_add")
                        termsAccepted -> desktopString("desktop_auto_urnetwork_choose_auto")
                        else -> desktopString("desktop_auto_urnetwork_terms")
                    },
                )
            }
            if (saveFailed) Text(desktopString("desktop_auto_save_failed"), color = MaterialTheme.colorScheme.error)
            if (showTerms && !termsAccepted) {
                UrnetworkTermsDialog(enableAuto, onDismiss = { showTerms = false })
            }
        }
    }
}
