package ru.ozero.app.ui.settings.engines

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.urnetwork.urnetworkBalanceCardState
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
                UrnetworkLoadingContent(Modifier.fillMaxSize().padding(padding))
            }
            UrnetworkSettingsUiState.NotConnected -> {
                val windowType by settingsVm.windowType.collectAsStateWithLifecycle()
                val fixedIp by settingsVm.fixedIpSize.collectAsStateWithLifecycle()
                val allowDirect by settingsVm.allowDirect.collectAsStateWithLifecycle()
                val provideNetworkMode by settingsVm.provideNetworkMode.collectAsStateWithLifecycle()
                val balanceState by settingsVm.balanceState.collectAsStateWithLifecycle()
                val (cardState, cardActions) = settingsModel(
                    windowType, fixedIp, allowDirect, provideNetworkMode, 0L,
                    settingsVm::selectWindowType, settingsVm::toggleFixedIpSize,
                    settingsVm::toggleAllowDirect, settingsVm::selectProvideNetworkMode, onOpenSharedTraffic,
                )
                UrnetworkDisconnectedContent(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                    banner = if (insufficientBalance) {
                        stringResource(R.string.urnetwork_insufficient_balance_title) to
                            stringResource(R.string.urnetwork_insufficient_balance_body)
                    } else {
                        null
                    },
                    balance = urnetworkBalanceCardState(balanceState),
                    connectFirst = stringResource(R.string.urnetwork_location_connect_first),
                    settings = cardState,
                    actions = cardActions,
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
    val targets = mutableMapOf<String, UrnetworkSdkBridge.LocationToken>()
    fun rows(
        prefix: String,
        items: List<UrnetworkLocationItem>,
        selected: (UrnetworkLocationItem) -> Boolean,
    ) = items.map { item ->
        val key = "$prefix/${System.identityHashCode(item.location)}"
        targets[key] = item.location
        UrnetworkLocationRowState(
            key, item.name, item.flag, item.providerCount, selected(item),
            isStable = item.isStable, isStrongPrivacy = item.isStrongPrivacy,
        )
    }
    val groups = listOf(
        UrnetworkLocationGroupState(
            stringResource(R.string.urnetwork_location_best_matches),
            rows("bm", bestMatches) { item ->
                !isBestAvailable &&
                    selectedLocation?.countryCode == item.location.countryCode &&
                    selectedLocation?.region == item.location.region &&
                    selectedLocation?.city == item.location.city
            },
        ),
        UrnetworkLocationGroupState(
            null,
            rows("c", countries) { item ->
                !isBestAvailable &&
                    selectedLocation?.countryCode == item.location.countryCode &&
                    selectedLocation?.region == null &&
                    selectedLocation?.city == null
            },
        ),
        UrnetworkLocationGroupState(
            stringResource(R.string.urnetwork_location_regions),
            rows("r", regions) { item ->
                !isBestAvailable &&
                    selectedLocation?.countryCode == item.location.countryCode &&
                    selectedLocation?.region == item.location.region &&
                    selectedLocation?.city == null
            },
        ),
        UrnetworkLocationGroupState(
            stringResource(R.string.urnetwork_location_cities),
            rows("ct", cities) { item ->
                !isBestAvailable &&
                    selectedLocation?.countryCode == item.location.countryCode &&
                    selectedLocation?.city == item.location.city
            },
        ),
    )
    val (settingsState, settingsActions) = settingsModel(
        windowType, fixedIp, allowDirect, provideNetworkMode, sharedTrafficBytes,
        onSelectWindowType, onToggleFixedIp, onToggleAllowDirect, onSelectProvideNetworkMode, onOpenSharedTraffic,
    )
    UrnetworkReadyContent(
        modifier = modifier,
        balance = urnetworkBalanceCardState(balanceState),
        settings = settingsState,
        actions = settingsActions,
        banner = if (insufficientBalance) {
            stringResource(R.string.urnetwork_insufficient_balance_title) to
                stringResource(R.string.urnetwork_insufficient_balance_body)
        } else {
            null
        },
        header = UrnetworkLocationHeaderState(
            title = stringResource(R.string.urnetwork_location_title),
            searchHint = stringResource(R.string.urnetwork_search_hint),
            query = searchQuery,
            bestAvailable = stringResource(R.string.urnetwork_location_best_available),
            bestSelected = isBestAvailable,
        ),
        onQueryChange = onSearchQueryChange,
        onSelectBest = { onSelect(null) },
        groups = groups,
        onSelectLocation = { key -> targets[key]?.let(onSelect) },
    )
}

@Suppress("LongParameterList")
@Composable
private fun settingsModel(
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
): Pair<UrnetworkSettingsState, UrnetworkSettingsActions> {
    val uriHandler = LocalUriHandler.current
    return Pair(
        UrnetworkSettingsState(
            provide = UrnetworkProvideState(
                title = stringResource(R.string.urnetwork_provide_title),
                modeTitle = stringResource(R.string.urnetwork_provide_network_mode_title),
                description = stringResource(R.string.urnetwork_provide_network_mode_desc),
                choices = listOf(
                    UrnetworkProvideNetworkMode.WIFI.name to
                        stringResource(R.string.urnetwork_provide_network_mode_wifi),
                    UrnetworkProvideNetworkMode.ALL.name to stringResource(R.string.urnetwork_provide_network_mode_all),
                ),
                selected = provideNetworkMode.name,
            ),
            trafficTitle = stringResource(R.string.urnetwork_shared_traffic_title),
            trafficValue = formatBytes(sharedTrafficBytes),
            modeLabels = UrnetworkModeLabels(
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
            selectedMode = windowType.rawValue,
            fixedIp = fixedIp,
            allowDirect = allowDirect,
            checkIpLabel = stringResource(R.string.urnetwork_check_ip),
        ),
        UrnetworkSettingsActions(
            selectProvide = { onSelectProvideNetworkMode(UrnetworkProvideNetworkMode.valueOf(it)) },
            openTraffic = onOpenSharedTraffic,
            selectMode = { onSelectWindowType(UrnetworkWindowType.fromRaw(it)) },
            toggleFixedIp = onToggleFixedIp,
            toggleAllowDirect = onToggleAllowDirect,
            checkIp = { runCatching { uriHandler.openUri("https://ur.io/ip") } },
        ),
    )
}
