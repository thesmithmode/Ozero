package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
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
    LaunchedEffect(model.operaRegion, serverState.region) {
        if (serverState.region != model.operaRegion) viewModel.checkServers(model.operaRegion)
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
        OperaSettingsContent(
            labels = operaLabels(model),
            autoEnabled = EngineId.OPERA in model.engineAutoPriority,
            region = model.operaRegion,
            selection = model.operaSelection,
            serverAddress = model.operaServerAddress,
            loading = serverState.loading || serverState.region != model.operaRegion,
            failed = serverState.failed,
            servers = serverState.servers.map { server ->
                OperaServerItem(
                    country = server.countryName.ifBlank { server.countryCode },
                    host = server.host,
                    address = server.address,
                    selection = server.selection,
                    latency = server.latencyMs?.let { stringResource(R.string.opera_server_ping, it) }
                        ?: stringResource(R.string.opera_server_unreachable),
                )
            },
            onAuto = viewModel::setAutoEnabled,
            onRegion = viewModel::selectRegion,
            onSelection = viewModel::selectServer,
            onAddress = viewModel::selectServerAddress,
            onRetry = { viewModel.checkServers(model.operaRegion) },
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun operaLabels(model: SettingsModel) = OperaLabels(
    summary = stringResource(R.string.settings_opera_summary),
    auto = stringResource(R.string.masque_auto_enabled),
    region = stringResource(R.string.opera_region),
    selection = stringResource(R.string.opera_selection),
    automatic = stringResource(R.string.opera_auto_selection),
    servers = stringResource(R.string.opera_servers_title),
    checking = stringResource(R.string.opera_checking_servers),
    failed = stringResource(R.string.opera_servers_load_error),
    retry = stringResource(R.string.opera_test_servers),
    empty = stringResource(R.string.opera_servers_empty),
    regions = listOf(
        OperaRegion.EU.name to stringResource(R.string.opera_region_europe),
        OperaRegion.AS.name to stringResource(R.string.opera_region_asia),
        OperaRegion.AM.name to stringResource(R.string.opera_region_americas),
    ),
    strategies = listOf(
        OperaServerSelection.FIRST.argument to stringResource(R.string.opera_first),
        OperaServerSelection.RANDOM.argument to stringResource(R.string.opera_random),
        OperaServerSelection.FASTEST.argument to stringResource(R.string.opera_fastest),
    ),
    selectedServer = model.operaServerAddress?.let {
        stringResource(R.string.opera_selected_server, it.substringAfter(','))
    },
)
