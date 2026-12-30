package ru.ozero.app.ui.settings.engines

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.settings.SettingsDropdown
import ru.ozero.app.ui.settings.SettingsToggle
import ru.ozero.enginegfvpn.GfVpnBundledSdk
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.GfVpnServerCatalog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GfVpnSettingsScreen(
    onBack: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    viewModel: GfVpnSettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current.applicationContext
    val available = remember(context) { GfVpnBundledSdk.isAvailable(context) }
    val model by viewModel.settings.collectAsStateWithLifecycle()
    val editable by viewModel.editable.collectAsStateWithLifecycle()
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = showAdvanced) { showAdvanced = false }

    Scaffold(
        topBar = {
            GfVpnSettingsTopBar(
                showAdvanced = showAdvanced,
                onBack = onBack,
                onCloseAdvanced = { showAdvanced = false },
                onOpenAdvanced = { showAdvanced = true },
            )
        },
    ) { padding ->
        val mainState = gfVpnMainState(available, editable)
        val countries = remember {
            gfVpnCountryItems(
                GfVpnServerCatalog.countries.map { (code, groups) -> code to groups.map { it to it } },
            )
        }
        val selectedCountry = GfVpnServerCatalog.countryFor(model.gfVpnOptions.serverSelection)
        val serverLabel = stringResource(R.string.gfvpn_server)
        val anyLabel = stringResource(R.string.gfvpn_any_server)
        val countryStates = countries.map { country ->
            val title = if (country.code.endsWith("0")) {
                stringResource(R.string.gfvpn_proxy_country, country.name)
            } else {
                country.name
            }
            GfVpnCountrySelectionState(
                country = country,
                label = { stringResource(R.string.gfvpn_country_entry, country.flag, title, country.choices.size) },
                selected = country.code == selectedCountry,
                selection = model.gfVpnOptions.serverSelection,
                enabled = editable,
                serverLabel = { serverLabel },
                anyLabel = { anyLabel },
            )
        }
        val select: (String) -> Unit = { value ->
            viewModel.updateOptions { it.copy(serverSelection = value) }
        }
        val countryActions = GfVpnCountrySelectionActions(select, select)

        GfVpnSettingsContent(
            advanced = showAdvanced,
            modifier = Modifier.padding(padding),
            main = {
                gfVpnMainScreen(
                    state = mainState,
                    actions = GfVpnMainActions(onOpenSplitTunnel, { showAdvanced = true }),
                    modes = { GfVpnServerModes(model.gfVpnOptions, editable, viewModel::updateOptions) },
                ) {
                    countryStates.forEach { gfVpnCountrySelectionItems(it, countryActions) }
                }
            },
            advancedContent = {},
            advancedPage = {
                GfVpnAdvancedPage(model.gfVpnOptions, editable, viewModel::updateOptions, padding)
            },
        )
    }
}

@Composable
private fun gfVpnMainState(available: Boolean, editable: Boolean): GfVpnMainState = GfVpnMainState(
    labels = GfVpnOverviewLabels(
        summary = stringResource(R.string.gfvpn_summary),
        availability = stringResource(if (available) R.string.gfvpn_installed else R.string.gfvpn_missing),
        editingWarning = stringResource(R.string.gfvpn_disconnect_to_edit).takeUnless { editable },
        splitTunnel = stringResource(R.string.settings_split_tunnel_title),
    ),
    editable = editable,
    countryTitle = stringResource(R.string.gfvpn_country),
    advancedTitle = stringResource(R.string.gfvpn_advanced_title),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GfVpnSettingsTopBar(
    showAdvanced: Boolean,
    onBack: () -> Unit,
    onCloseAdvanced: () -> Unit,
    onOpenAdvanced: () -> Unit,
) {
    TopAppBar(
        title = {
            Text(
                if (showAdvanced) stringResource(R.string.gfvpn_advanced_title) else EngineId.GFVPN.displayName,
            )
        },
        navigationIcon = {
            IconButton(onClick = { if (showAdvanced) onCloseAdvanced() else onBack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.settings_back))
            }
        },
        actions = {
            if (!showAdvanced) {
                GfVpnAdvancedButton(stringResource(R.string.gfvpn_advanced_title), onOpenAdvanced)
            }
        },
    )
}

@Composable
private fun GfVpnAdvancedPage(
    options: GfVpnOptions,
    editable: Boolean,
    update: ((GfVpnOptions) -> GfVpnOptions) -> Unit,
    padding: PaddingValues,
) {
    Column(
        modifier = Modifier
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (!editable) Text(stringResource(R.string.gfvpn_disconnect_to_edit))
        GfVpnAdvancedOptions(options, editable, update)
        Text(stringResource(R.string.gfvpn_trust_warning), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun GfVpnAdvancedOptions(
    options: GfVpnOptions,
    enabled: Boolean,
    update: ((GfVpnOptions) -> GfVpnOptions) -> Unit,
) {
    val effective = options.effective()
    val auto = stringResource(R.string.gfvpn_auto)
    val transports = listOf(
        "" to auto, "DNSTT" to "DNSTT", "H2" to "Hysteria 2", "MK" to "Meek",
        "V2H" to "V2Ray HTTP", "V2W" to "V2Ray WebSocket", "VKT" to "VK-TURN",
        "WT" to "WebTunnel", "XRXH" to "XRay XHTTP",
    )
    SettingsDropdown(
        stringResource(R.string.gfvpn_transport),
        effective.transport,
        transports,
        enabled && options.serverSelection != "whitelist-ru",
    ) { value -> update { it.copy(transport = value) } }
    SettingsDropdown(
        stringResource(R.string.gfvpn_connections),
        effective.simultaneousConnections.toString(),
        listOf("0" to auto) + (1..4).map { it.toString() to it.toString() },
        enabled && !options.managedConcurrency,
    ) { value -> update { it.copy(simultaneousConnections = value.toInt()) } }
    SettingsDropdown(
        stringResource(R.string.gfvpn_attempts),
        effective.maxConcurrentAttempts.toString(),
        listOf("0" to auto) + (1..10).map { it.toString() to it.toString() },
        enabled && !options.managedConcurrency,
    ) { value -> update { it.copy(maxConcurrentAttempts = value.toInt()) } }
    SettingsDropdown(
        stringResource(R.string.gfvpn_rotation),
        effective.rotation,
        listOf(
            "" to auto,
            "true" to stringResource(R.string.gfvpn_enabled),
            "false" to stringResource(R.string.gfvpn_disabled),
        ),
        enabled && !options.managedConcurrency,
    ) { value -> update { it.copy(rotation = value) } }
    if (options.managedConcurrency) Text(stringResource(R.string.gfvpn_managed_options))
    HorizontalDivider()
    SettingsToggle(stringResource(R.string.gfvpn_update_config), options.autoUpdate, enabled) { value ->
        update { it.copy(autoUpdate = value) }
    }
    SettingsToggle(stringResource(R.string.gfvpn_cached_nodes), options.cachedNodes, enabled) { value ->
        update { it.copy(cachedNodes = value) }
    }
    SettingsToggle(stringResource(R.string.gfvpn_bypass_local), options.bypassLocalServices, enabled) { value ->
        update { it.copy(bypassLocalServices = value) }
    }
    Text(stringResource(R.string.gfvpn_bypass_local_summary), style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun GfVpnServerModes(
    options: GfVpnOptions,
    enabled: Boolean,
    update: ((GfVpnOptions) -> GfVpnOptions) -> Unit,
) {
    val serverModes = listOf(
        "auto" to stringResource(R.string.gfvpn_auto),
        "performance" to stringResource(R.string.gfvpn_performance),
        "reliability" to stringResource(R.string.gfvpn_reliability),
        "whitelist-ru" to stringResource(R.string.gfvpn_whitelist),
    )
    GfVpnModeSection(
        title = stringResource(R.string.gfvpn_server_selection),
        hint = stringResource(R.string.gfvpn_mode_country_hint),
        selection = options.serverSelection,
        modes = serverModes,
        enabled = enabled,
        onSelect = { value -> update { it.copy(serverSelection = value) } },
    )
}
