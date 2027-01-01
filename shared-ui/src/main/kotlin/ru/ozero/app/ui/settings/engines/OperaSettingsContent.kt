package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal data class OperaServerItem(
    val country: String,
    val host: String,
    val address: String,
    val selection: String,
    val latency: String? = null,
)

internal data class OperaLabels(
    val summary: String,
    val auto: String,
    val region: String,
    val selection: String,
    val automatic: String,
    val servers: String,
    val checking: String,
    val failed: String,
    val retry: String,
    val empty: String,
    val regions: List<Pair<String, String>>,
    val strategies: List<Pair<String, String>>,
    val selectedServer: String?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OperaSettingsScreen(
    backLabel: String,
    onBack: () -> Unit,
    labels: OperaLabels,
    autoEnabled: Boolean,
    region: String,
    selection: String,
    serverAddress: String?,
    loading: Boolean,
    failed: Boolean,
    servers: List<OperaServerItem>,
    onAuto: (Boolean) -> Unit,
    onRegion: (String) -> Unit,
    onSelection: (String) -> Unit,
    onAddress: (String?) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
    scrollState: ScrollState = rememberScrollState(),
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Opera Proxy") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, backLabel)
                    }
                },
            )
        },
    ) { padding ->
        OperaSettingsContent(
            labels = labels,
            autoEnabled = autoEnabled,
            region = region,
            selection = selection,
            serverAddress = serverAddress,
            loading = loading,
            failed = failed,
            servers = servers,
            onAuto = onAuto,
            onRegion = onRegion,
            onSelection = onSelection,
            onAddress = onAddress,
            onRetry = onRetry,
            modifier = modifier.padding(padding),
            saveError = saveError,
            scrollState = scrollState,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OperaSettingsContent(
    labels: OperaLabels,
    autoEnabled: Boolean,
    region: String,
    selection: String,
    serverAddress: String?,
    loading: Boolean,
    failed: Boolean,
    servers: List<OperaServerItem>,
    onAuto: (Boolean) -> Unit,
    onRegion: (String) -> Unit,
    onSelection: (String) -> Unit,
    onAddress: (String?) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
    scrollState: ScrollState = rememberScrollState(),
) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(scrollState).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(labels.summary, style = MaterialTheme.typography.bodyMedium)
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(labels.auto, modifier = Modifier.weight(1f))
            Switch(checked = autoEnabled, onCheckedChange = onAuto)
        }
        HorizontalDivider()
        Text(labels.region, style = MaterialTheme.typography.titleMedium)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            labels.regions.forEach { (key, label) ->
                FilterChip(selected = region == key, onClick = { onRegion(key) }, label = { Text(label) })
            }
        }
        Text(labels.selection, style = MaterialTheme.typography.titleMedium)
        FilterChip(
            selected = serverAddress == null,
            onClick = { onAddress(null) },
            label = { Text(labels.automatic) },
        )
        if (serverAddress == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                labels.strategies.forEach { (key, label) ->
                    FilterChip(selected = selection == key, onClick = { onSelection(key) }, label = { Text(label) })
                }
            }
        } else {
            labels.selectedServer?.let { Text(it) }
        }
        saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(labels.servers, style = MaterialTheme.typography.titleMedium)
        if (loading) {
            Text(labels.checking)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            return@Column
        }
        if (failed) {
            Text(labels.failed)
            Button(onClick = onRetry) { Text(labels.retry) }
        } else if (servers.isEmpty()) {
            Text(labels.empty)
        }
        servers.groupBy { it.country }.entries.sortedWith(
            compareByDescending<Map.Entry<String, List<OperaServerItem>>> { it.value.size }.thenBy { it.key },
        ).forEach { (country, group) ->
            Text("$country (${group.size})", style = MaterialTheme.typography.titleSmall)
            group.forEach { server ->
                OperaServerRow(server, serverAddress == server.selection) { onAddress(server.selection) }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun OperaServerRow(server: OperaServerItem, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.weight(1f)) {
            Text(server.host.ifBlank { server.address }, style = MaterialTheme.typography.bodyMedium)
            Text(server.address, style = MaterialTheme.typography.bodySmall)
        }
        server.latency?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}
