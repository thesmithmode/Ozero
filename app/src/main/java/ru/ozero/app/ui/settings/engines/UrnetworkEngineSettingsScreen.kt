package ru.ozero.app.ui.settings.engines

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.urnetwork.UrnetworkBalanceCard
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrnetworkEngineSettingsScreen(
    onBack: () -> Unit,
    onOpenSharedTraffic: () -> Unit,
    settingsVm: UrnetworkEngineSettingsViewModel = hiltViewModel(),
    locationsVm: UrnetworkLocationsViewModel = hiltViewModel(),
) {
    BackHandler(onBack = onBack)
    val state by locationsVm.uiState.collectAsStateWithLifecycle()
    val insufficientBalance by settingsVm.insufficientBalance.collectAsStateWithLifecycle()
    Scaffold(
        modifier = Modifier.testTag("urnetwork_settings"),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.urnetwork_settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        val current = state
        when (current) {
            UrnetworkSettingsUiState.Loading -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                }
            }
            UrnetworkSettingsUiState.NotConnected -> {
                val windowType by settingsVm.windowType.collectAsStateWithLifecycle()
                val fixedIp by settingsVm.fixedIpSize.collectAsStateWithLifecycle()
                val allowDirect by settingsVm.allowDirect.collectAsStateWithLifecycle()
                val provideNetworkMode by settingsVm.provideNetworkMode.collectAsStateWithLifecycle()
                val balanceState by settingsVm.balanceState.collectAsStateWithLifecycle()
                UrnetworkLocationScreen(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    balance = {},
                    settings = {},
                    locations = {},
                    scrollDisconnected = false,
                    disconnected = {
                        UrnetworkDisconnectedContent(
                            banner = if (insufficientBalance) ({ InsufficientBalanceBanner() }) else null,
                            balance = { UrnetworkBalanceCard(state = balanceState) },
                            connectFirst = {
                                UrnetworkConnectFirstCard(stringResource(R.string.urnetwork_location_connect_first))
                            },
                            settings = {
                                SettingsCard(
                                    windowType = windowType,
                                    fixedIp = fixedIp,
                                    allowDirect = allowDirect,
                                    provideNetworkMode = provideNetworkMode,
                                    sharedTrafficBytes = 0L,
                                    onSelectWindowType = settingsVm::selectWindowType,
                                    onToggleFixedIp = settingsVm::toggleFixedIpSize,
                                    onToggleAllowDirect = settingsVm::toggleAllowDirect,
                                    onSelectProvideNetworkMode = settingsVm::selectProvideNetworkMode,
                                    onOpenSharedTraffic = onOpenSharedTraffic,
                                )
                            },
                        )
                    },
                )
            }
            is UrnetworkSettingsUiState.Ready -> {
                val searchQuery by locationsVm.searchQuery.collectAsStateWithLifecycle()
                val windowType by settingsVm.windowType.collectAsStateWithLifecycle()
                val fixedIp by settingsVm.fixedIpSize.collectAsStateWithLifecycle()
                val allowDirect by settingsVm.allowDirect.collectAsStateWithLifecycle()
                val provideNetworkMode by settingsVm.provideNetworkMode.collectAsStateWithLifecycle()
                val sharedTrafficBytes by settingsVm.sharedTrafficBytes.collectAsStateWithLifecycle()
                val balanceState by settingsVm.balanceState.collectAsStateWithLifecycle()
                LocationListContent(
                    modifier = Modifier.padding(padding),
                    countries = current.countries,
                    regions = current.regions,
                    cities = current.cities,
                    bestMatches = current.bestMatches,
                    selectedLocation = current.selectedLocation,
                    searchQuery = searchQuery,
                    windowType = windowType,
                    fixedIp = fixedIp,
                    allowDirect = allowDirect,
                    provideNetworkMode = provideNetworkMode,
                    sharedTrafficBytes = sharedTrafficBytes,
                    balanceState = balanceState,
                    insufficientBalance = insufficientBalance,
                    onSearchQueryChange = locationsVm::setSearchQuery,
                    onSelect = locationsVm::selectLocation,
                    onSelectWindowType = settingsVm::selectWindowType,
                    onToggleFixedIp = settingsVm::toggleFixedIpSize,
                    onToggleAllowDirect = settingsVm::toggleAllowDirect,
                    onSelectProvideNetworkMode = settingsVm::selectProvideNetworkMode,
                    onOpenSharedTraffic = onOpenSharedTraffic,
                )
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun LocationListContent(
    modifier: Modifier,
    countries: List<UrnetworkLocationItem>,
    regions: List<UrnetworkLocationItem>,
    cities: List<UrnetworkLocationItem>,
    bestMatches: List<UrnetworkLocationItem>,
    selectedLocation: UrnetworkSdkBridge.LocationToken?,
    searchQuery: String,
    windowType: UrnetworkWindowType,
    fixedIp: Boolean,
    allowDirect: Boolean,
    provideNetworkMode: UrnetworkProvideNetworkMode,
    sharedTrafficBytes: Long,
    balanceState: UrnetworkBalanceState,
    insufficientBalance: Boolean,
    onSearchQueryChange: (String) -> Unit,
    onSelect: (UrnetworkSdkBridge.LocationToken?) -> Unit,
    onSelectWindowType: (UrnetworkWindowType) -> Unit,
    onToggleFixedIp: (Boolean) -> Unit,
    onToggleAllowDirect: (Boolean) -> Unit,
    onSelectProvideNetworkMode: (UrnetworkProvideNetworkMode) -> Unit,
    onOpenSharedTraffic: () -> Unit,
) {
    val isBestAvailable = selectedLocation == null || selectedLocation.bestAvailable
    UrnetworkLocationScreen(
        modifier = modifier.padding(horizontal = 16.dp),
        before = {
            if (insufficientBalance) {
                item { InsufficientBalanceBanner(modifier = Modifier.padding(top = 12.dp)) }
            }
        },
        balance = {
            UrnetworkBalanceCard(state = balanceState, modifier = Modifier.padding(top = 12.dp))
        },
        settings = {
            Column(modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) {
                SettingsCard(
                    windowType = windowType,
                    fixedIp = fixedIp,
                    allowDirect = allowDirect,
                    provideNetworkMode = provideNetworkMode,
                    sharedTrafficBytes = sharedTrafficBytes,
                    onSelectWindowType = onSelectWindowType,
                    onToggleFixedIp = onToggleFixedIp,
                    onToggleAllowDirect = onToggleAllowDirect,
                    onSelectProvideNetworkMode = onSelectProvideNetworkMode,
                    onOpenSharedTraffic = onOpenSharedTraffic,
                )
                UrnetworkLocationTitle(stringResource(R.string.urnetwork_location_title))
                UrnetworkLocationSearch(
                    query = searchQuery,
                    hint = stringResource(R.string.urnetwork_search_hint),
                    onQueryChange = onSearchQueryChange,
                )
            }
        },
        locations = {
            if (searchQuery.isEmpty()) {
                item {
                    UrnetworkLocationListItem(
                        name = stringResource(R.string.urnetwork_location_best_available),
                        flag = "",
                        providerCount = 0,
                        selected = isBestAvailable,
                        onClick = { onSelect(null) },
                    )
                }
            }
            if (bestMatches.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.urnetwork_location_best_matches),
                        style = MaterialTheme.typography.titleSmall,
                        color = OzeroPalette.Text2,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                    )
                }
                items(bestMatches, key = { "bm/${System.identityHashCode(it.location)}" }) { item ->
                    val selected = !isBestAvailable &&
                        selectedLocation?.countryCode == item.location.countryCode &&
                        selectedLocation?.region == item.location.region &&
                        selectedLocation?.city == item.location.city
                    UrnetworkLocationListItem(
                        name = item.name,
                        flag = item.flag,
                        providerCount = item.providerCount,
                        selected = selected,
                        isStable = item.isStable,
                        isStrongPrivacy = item.isStrongPrivacy,
                        onClick = { onSelect(item.location) },
                    )
                }
            }
            if (countries.isNotEmpty()) {
                items(countries, key = { "c/${System.identityHashCode(it.location)}" }) { item ->
                    val selected = !isBestAvailable &&
                        selectedLocation?.countryCode == item.location.countryCode &&
                        selectedLocation?.region == null &&
                        selectedLocation?.city == null
                    UrnetworkLocationListItem(
                        name = item.name,
                        flag = item.flag,
                        providerCount = item.providerCount,
                        selected = selected,
                        isStable = item.isStable,
                        isStrongPrivacy = item.isStrongPrivacy,
                        onClick = { onSelect(item.location) },
                    )
                }
            }
            if (regions.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.urnetwork_location_regions),
                        style = MaterialTheme.typography.titleSmall,
                        color = OzeroPalette.Text2,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                    )
                }
                items(regions, key = { "r/${System.identityHashCode(it.location)}" }) { item ->
                    val selected = !isBestAvailable &&
                        selectedLocation?.countryCode == item.location.countryCode &&
                        selectedLocation?.region == item.location.region &&
                        selectedLocation?.city == null
                    UrnetworkLocationListItem(
                        name = item.name,
                        flag = item.flag,
                        providerCount = item.providerCount,
                        selected = selected,
                        isStable = item.isStable,
                        isStrongPrivacy = item.isStrongPrivacy,
                        onClick = { onSelect(item.location) },
                    )
                }
            }
            if (cities.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.urnetwork_location_cities),
                        style = MaterialTheme.typography.titleSmall,
                        color = OzeroPalette.Text2,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                    )
                }
                items(cities, key = { "ct/${System.identityHashCode(it.location)}" }) { item ->
                    val selected = !isBestAvailable &&
                        selectedLocation?.countryCode == item.location.countryCode &&
                        selectedLocation?.city == item.location.city
                    UrnetworkLocationListItem(
                        name = item.name,
                        flag = item.flag,
                        providerCount = item.providerCount,
                        selected = selected,
                        isStable = item.isStable,
                        isStrongPrivacy = item.isStrongPrivacy,
                        onClick = { onSelect(item.location) },
                    )
                }
            }
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun SettingsCard(
    windowType: UrnetworkWindowType,
    fixedIp: Boolean,
    allowDirect: Boolean,
    provideNetworkMode: UrnetworkProvideNetworkMode,
    sharedTrafficBytes: Long,
    onSelectWindowType: (UrnetworkWindowType) -> Unit,
    onToggleFixedIp: (Boolean) -> Unit,
    onToggleAllowDirect: (Boolean) -> Unit,
    onSelectProvideNetworkMode: (UrnetworkProvideNetworkMode) -> Unit,
    onOpenSharedTraffic: () -> Unit,
) {
    UrnetworkSettingsCard(
        provide = {
            ProvideSection(
                provideNetworkMode = provideNetworkMode,
                onSelectProvideNetworkMode = onSelectProvideNetworkMode,
            )
        },
        traffic = { SharedTrafficSection(sharedTrafficBytes, onOpenSharedTraffic) },
        mode = {
            ModeSection(
                selected = windowType,
                fixedIp = fixedIp,
                allowDirect = allowDirect,
                onSelect = onSelectWindowType,
                onToggleFixedIp = onToggleFixedIp,
                onToggleAllowDirect = onToggleAllowDirect,
            )
        },
        checkIp = { CheckIpRow() },
    )
}

@Composable
private fun ProvideSection(
    provideNetworkMode: UrnetworkProvideNetworkMode,
    onSelectProvideNetworkMode: (UrnetworkProvideNetworkMode) -> Unit,
) {
    SectionLabel(stringResource(R.string.urnetwork_provide_title))
    ProvideNetworkModeSection(
        selected = provideNetworkMode,
        onSelect = onSelectProvideNetworkMode,
    )
    UrnetworkSectionDivider()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProvideNetworkModeSection(
    selected: UrnetworkProvideNetworkMode,
    onSelect: (UrnetworkProvideNetworkMode) -> Unit,
) {
    val modes = listOf(
        UrnetworkProvideNetworkMode.WIFI to R.string.urnetwork_provide_network_mode_wifi,
        UrnetworkProvideNetworkMode.ALL to R.string.urnetwork_provide_network_mode_all,
    )
    SectionLabel(stringResource(R.string.urnetwork_provide_network_mode_title))
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    ) {
        modes.forEachIndexed { index, (mode, labelRes) ->
            SegmentedButton(
                selected = mode == selected,
                onClick = { onSelect(mode) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
            ) {
                Text(stringResource(labelRes))
            }
        }
    }
    Text(
        text = stringResource(R.string.urnetwork_provide_network_mode_desc),
        style = MaterialTheme.typography.bodySmall,
        color = OzeroPalette.Text3,
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun ModeSection(
    selected: UrnetworkWindowType,
    fixedIp: Boolean,
    allowDirect: Boolean,
    onSelect: (UrnetworkWindowType) -> Unit,
    onToggleFixedIp: (Boolean) -> Unit,
    onToggleAllowDirect: (Boolean) -> Unit,
) {
    UrnetworkModeSection(
        selected = selected.rawValue,
        fixedIp = fixedIp,
        allowDirect = allowDirect,
        labels = UrnetworkModeLabels(
            title = stringResource(R.string.urnetwork_mode_title),
            choices = listOf(
                "auto" to stringResource(R.string.urnetwork_mode_auto),
                "quality" to stringResource(R.string.urnetwork_mode_quality),
                "speed" to stringResource(R.string.urnetwork_mode_speed),
            ),
            hint = stringResource(R.string.urnetwork_mode_hint),
            fixedIp = stringResource(R.string.urnetwork_fixed_ip_size),
            enhancedAnonymization = stringResource(R.string.urnetwork_enhanced_anonymization),
        ),
        onSelect = { onSelect(UrnetworkWindowType.fromRaw(it)) },
        onToggleFixedIp = onToggleFixedIp,
        onToggleAllowDirect = onToggleAllowDirect,
    )
}

@Composable
private fun CheckIpRow() {
    val uriHandler = LocalUriHandler.current
    UrnetworkCheckIpRow(
        label = stringResource(R.string.urnetwork_check_ip),
        onClick = { runCatching { uriHandler.openUri("https://ur.io/ip") } },
    )
}

@Composable
private fun SharedTrafficSection(sharedTrafficBytes: Long, onClick: () -> Unit) {
    UrnetworkSharedTrafficRow(
        title = stringResource(R.string.urnetwork_shared_traffic_title),
        onClick = onClick,
        value = {
            Text(
                text = formatBytes(sharedTrafficBytes),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Text2,
            )
        },
    )
}

@Composable
private fun InsufficientBalanceBanner(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("urnetwork_insufficient_balance_banner"),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1),
        border = BorderStroke(1.dp, OzeroPalette.StateDanger),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.urnetwork_insufficient_balance_title),
                style = MaterialTheme.typography.titleSmall,
                color = OzeroPalette.StateDanger,
            )
            Text(
                text = stringResource(R.string.urnetwork_insufficient_balance_body),
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroPalette.Text2,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = OzeroPalette.Text3,
    )
}
