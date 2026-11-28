package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaRegion
import ru.ozero.engineopera.OperaServerSelection
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OperaEngineSettingsScreen(
    onBack: () -> Unit,
    viewModel: OperaEngineSettingsViewModel = hiltViewModel(),
) {
    val model by viewModel.settings.collectAsStateWithLifecycle()
    val serverState by viewModel.servers.collectAsStateWithLifecycle()
    LaunchedEffect(model.operaRegion) {
        viewModel.checkServers(model.operaRegion)
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Opera Proxy") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.settings_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.settings_opera_summary), style = MaterialTheme.typography.bodyMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.masque_auto_enabled), modifier = Modifier.weight(1f))
                Switch(
                    checked = EngineId.OPERA in model.engineAutoPriority,
                    onCheckedChange = viewModel::setAutoEnabled,
                )
            }
            HorizontalDivider()
            Text(stringResource(R.string.opera_region), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OperaRegion.entries.forEach { region ->
                    val label = stringResource(
                        when (region) {
                            OperaRegion.EU -> R.string.opera_region_europe
                            OperaRegion.AS -> R.string.opera_region_asia
                            OperaRegion.AM -> R.string.opera_region_americas
                        },
                    )
                    FilterChip(
                        selected = model.operaRegion == region.name,
                        onClick = { viewModel.selectRegion(region.name) },
                        label = { Text(label) },
                    )
                }
            }
            OperaSelection(model, viewModel)
            OperaServers(model, serverState, viewModel)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OperaSelection(model: SettingsModel, viewModel: OperaEngineSettingsViewModel) {
    Text(stringResource(R.string.opera_selection), style = MaterialTheme.typography.titleMedium)
    FilterChip(
        selected = model.operaServerAddress == null,
        onClick = { viewModel.selectServerAddress(null) },
        label = { Text(stringResource(R.string.opera_auto_selection)) },
    )
    if (model.operaServerAddress == null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperaServerSelection.entries.forEach { selection ->
                FilterChip(
                    selected = model.operaSelection == selection.argument,
                    onClick = { viewModel.selectServer(selection.argument) },
                    label = {
                        Text(
                            stringResource(
                                when (selection) {
                                    OperaServerSelection.FIRST -> R.string.opera_first
                                    OperaServerSelection.RANDOM -> R.string.opera_random
                                    OperaServerSelection.FASTEST -> R.string.opera_fastest
                                },
                            ),
                        )
                    },
                )
            }
        }
    }
    model.operaServerAddress?.let { address ->
        Text(stringResource(R.string.opera_selected_server, address.substringAfter(',')))
    }
}

@Composable
private fun OperaServers(
    model: SettingsModel,
    serverState: OperaEngineSettingsViewModel.ServerListState,
    viewModel: OperaEngineSettingsViewModel,
) {
    Text(stringResource(R.string.opera_servers_title), style = MaterialTheme.typography.titleMedium)
    if (serverState.loading || serverState.region != model.operaRegion) {
        Text(stringResource(R.string.opera_checking_servers))
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    } else {
        if (serverState.failed) {
            Text(stringResource(R.string.opera_servers_load_error))
            Button(onClick = { viewModel.checkServers(model.operaRegion) }) {
                Text(stringResource(R.string.opera_test_servers))
            }
        }
        if (!serverState.loading && !serverState.failed && serverState.servers.isEmpty()) {
            Text(stringResource(R.string.opera_servers_empty))
        }
        if (serverState.servers.isNotEmpty()) {
            val groups = serverState.servers.groupBy { it.countryName.ifBlank { it.countryCode } }
            groups.entries.sortedWith(
                compareByDescending<Map.Entry<String, List<OperaProxyServer>>> { it.value.size }.thenBy { it.key },
            ).forEach { (country, servers) ->
                Text("$country (${servers.size})", style = MaterialTheme.typography.titleSmall)
                servers.forEach { server ->
                    OperaServerRow(
                        server = server,
                        selected = model.operaServerAddress == server.selection,
                        onSelect = { viewModel.selectServerAddress(server.selection) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun OperaServerRow(server: OperaProxyServer, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.weight(1f)) {
            Text(server.host.ifBlank { server.address }, style = MaterialTheme.typography.bodyMedium)
            Text(server.address, style = MaterialTheme.typography.bodySmall)
        }
        val latency = server.latencyMs
        Text(
            if (latency == null) {
                stringResource(R.string.opera_server_unreachable)
            } else {
                stringResource(R.string.opera_server_ping, latency)
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
