package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopSelection
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState

internal const val DESKTOP_OPERA_SCROLL_CONTAINER_TAG = "desktop-opera-settings-scroll"

/**
 * Mirrors app/.../settings/engines/OperaEngineSettingsScreen.kt: summary, auto-mode switch, region chips,
 * automatic selection or a server picked from the region catalog. Every choice is saved immediately.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopOperaSettingsScreen(
    region: String,
    selection: String,
    serverAddress: String?,
    serverList: OperaDesktopServerListState,
    autoEnabled: Boolean,
    saveError: String?,
    onAutoEnabledChange: (Boolean) -> Unit,
    onCheckServers: (region: String) -> Unit,
    onSave: (region: String, selection: String, serverAddress: String?) -> Boolean,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    LaunchedEffect(region, serverList.region) {
        if (serverList.region != region) onCheckServers(region)
    }
    Column(
        modifier = modifier.fillMaxWidth()
            .testTag(DESKTOP_OPERA_SCROLL_CONTAINER_TAG)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(desktopString("settings_opera_summary"), style = MaterialTheme.typography.bodyMedium)
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(desktopString("masque_auto_enabled"), modifier = Modifier.weight(1f))
            Switch(checked = autoEnabled, onCheckedChange = onAutoEnabledChange)
        }
        HorizontalDivider()
        Text(desktopString("opera_region"), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperaDesktopRegion.entries.forEach { option ->
                FilterChip(
                    selected = region == option.name,
                    onClick = { if (region != option.name) onSave(option.name, selection, serverAddress) },
                    label = { Text(desktopString(option.labelKey())) },
                )
            }
        }
        Text(desktopString("opera_selection"), style = MaterialTheme.typography.titleMedium)
        FilterChip(
            selected = serverAddress == null,
            onClick = { onSave(region, selection, null) },
            label = { Text(desktopString("opera_auto_selection")) },
        )
        if (serverAddress == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OperaDesktopSelection.entries.forEach { option ->
                    FilterChip(
                        selected = selection == option.name,
                        onClick = { onSave(region, option.name, null) },
                        label = { Text(desktopString(option.labelKey())) },
                    )
                }
            }
        } else {
            Text(desktopString("opera_selected_server", serverAddress.substringAfter(',')))
        }
        saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OperaServers(
            region = region,
            serverAddress = serverAddress,
            state = serverList,
            onCheckServers = onCheckServers,
            onSelectAddress = { address -> onSave(region, selection, address) },
        )
    }
}

@Composable
private fun OperaServers(
    region: String,
    serverAddress: String?,
    state: OperaDesktopServerListState,
    onCheckServers: (region: String) -> Unit,
    onSelectAddress: (address: String) -> Unit,
) {
    Text(desktopString("opera_servers_title"), style = MaterialTheme.typography.titleMedium)
    if (state.loading || state.region != region) {
        Text(desktopString("opera_checking_servers"))
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        return
    }
    if (state.failed) {
        Text(desktopString("opera_servers_load_error"), color = MaterialTheme.colorScheme.error)
        Button(onClick = { onCheckServers(region) }) { Text(desktopString("opera_test_servers")) }
    } else if (state.servers.isEmpty()) {
        Text(desktopString("opera_servers_empty"))
    }
    state.servers.groupBy { it.countryName.ifBlank { it.countryCode } }.entries.sortedWith(
        compareByDescending<Map.Entry<String, List<OperaDesktopServer>>> { it.value.size }.thenBy { it.key },
    ).forEach { (country, countryServers) ->
        Text("$country (${countryServers.size})", style = MaterialTheme.typography.titleSmall)
        countryServers.forEach { server ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .selectable(
                        selected = serverAddress == server.selection,
                        role = Role.RadioButton,
                        onClick = { onSelectAddress(server.selection) },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = serverAddress == server.selection, onClick = null)
                Column(modifier = Modifier.weight(1f)) {
                    Text(server.host.ifBlank { server.address }, style = MaterialTheme.typography.bodyMedium)
                    Text(server.address, style = MaterialTheme.typography.bodySmall)
                }
            }
            HorizontalDivider()
        }
    }
}

private fun OperaDesktopRegion.labelKey(): String = when (this) {
    OperaDesktopRegion.EU -> "opera_region_europe"
    OperaDesktopRegion.AS -> "opera_region_asia"
    OperaDesktopRegion.AM -> "opera_region_americas"
}

private fun OperaDesktopSelection.labelKey(): String = when (this) {
    OperaDesktopSelection.FIRST -> "opera_first"
    OperaDesktopSelection.RANDOM -> "opera_random"
    OperaDesktopSelection.FASTEST -> "opera_fastest"
}
