package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.SharedAutoModeScreen

/** Desktop port of Android AutoModeSettingsScreen and AutoPriorityContent. */
@Composable
fun DesktopAutoModeSettingsScreen(
    priority: List<String>,
    manualEngineId: String?,
    onMove: (engineId: String, delta: Int) -> Unit,
    proxyChainEnabled: Boolean,
    onProxyChainEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
    onBack: () -> Unit = {},
) {
    SharedAutoModeScreen(
        title = desktopString("auto_mode_screen_title"),
        backDescription = desktopString("settings_back"),
        onBack = onBack,
        priority = priority.filter { it in DESKTOP_SELECTABLE_ENGINE_IDS }.distinctBy(::desktopVisibleEngineId),
        id = { it },
        name = { DesktopEngineOption.valueOf(desktopVisibleEngineId(it) ?: it).displayName },
        onMove = onMove,
        warning = if (manualEngineId != null) desktopString("auto_mode_inactive_warning") else null,
        summary = desktopString("settings_auto_priority_summary"),
        up = desktopString("settings_auto_priority_move_up"),
        down = desktopString("settings_auto_priority_move_down"),
        modifier = modifier,
        before = {
            if (saveError != null) {
                Text(
                    text = saveError,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        },
        after = {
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
        },
    )
}
