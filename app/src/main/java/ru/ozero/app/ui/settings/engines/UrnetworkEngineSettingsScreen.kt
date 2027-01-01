package ru.ozero.app.ui.settings.engines

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.urnetwork.urnetworkBalanceCardState
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType

@Composable
fun UrnetworkEngineSettingsScreen(
    onBack: () -> Unit,
    onOpenSharedTraffic: () -> Unit,
    settingsVm: UrnetworkEngineSettingsViewModel = hiltViewModel(),
    locationsVm: UrnetworkLocationsViewModel = hiltViewModel(),
) {
    BackHandler(onBack = onBack)
    val state by key(locationsVm) { locationsVm.uiState.collectAsStateWithLifecycle() }
    val insufficientBalance by settingsVm.insufficientBalance.collectAsStateWithLifecycle()
    UrnetworkSettingsScreen(
        title = stringResource(R.string.urnetwork_settings_title),
        connectFirst = stringResource(R.string.urnetwork_location_connect_first),
        backLabel = stringResource(R.string.settings_back),
        onBack = onBack,
        data = if (state == UrnetworkSettingsUiState.Loading) {
            null
        } else {
            settingsData(
                state as? UrnetworkSettingsUiState.Ready, settingsVm, locationsVm,
                insufficientBalance, onOpenSharedTraffic,
            )
        },
    )
}

@Composable
private fun settingsData(
    ready: UrnetworkSettingsUiState.Ready?,
    settingsVm: UrnetworkEngineSettingsViewModel,
    locationsVm: UrnetworkLocationsViewModel,
    insufficientBalance: Boolean,
    onOpenSharedTraffic: () -> Unit,
): UrnetworkScreenData {
    val windowType by settingsVm.windowType.collectAsStateWithLifecycle()
    val fixedIp by settingsVm.fixedIpSize.collectAsStateWithLifecycle()
    val allowDirect by settingsVm.allowDirect.collectAsStateWithLifecycle()
    val provideNetworkMode by settingsVm.provideNetworkMode.collectAsStateWithLifecycle()
    val balanceState by settingsVm.balanceState.collectAsStateWithLifecycle()
    val sharedTrafficBytes = if (ready != null) {
        settingsVm.sharedTrafficBytes.collectAsStateWithLifecycle().value
    } else {
        0L
    }
    val (settingsState, settingsActions) = settingsModel(
        windowType, fixedIp, allowDirect, provideNetworkMode, sharedTrafficBytes,
        settingsVm::selectWindowType, settingsVm::toggleFixedIpSize,
        settingsVm::toggleAllowDirect, settingsVm::selectProvideNetworkMode, onOpenSharedTraffic,
    )
    return UrnetworkScreenData(
        locations = ready?.let {
            locationCatalog(
                it, locationsVm.searchQuery.collectAsStateWithLifecycle().value,
                locationsVm::setSearchQuery, locationsVm::selectLocation,
            )
        },
        balance = urnetworkBalanceCardState(balanceState),
        settings = settingsState,
        actions = settingsActions,
        banner = if (insufficientBalance) {
            stringResource(R.string.urnetwork_insufficient_balance_title) to
                stringResource(R.string.urnetwork_insufficient_balance_body)
        } else {
            null
        },
    )
}

@Composable
private fun locationCatalog(
    ready: UrnetworkSettingsUiState.Ready,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onSelect: (UrnetworkSdkBridge.LocationToken?) -> Unit,
): UrnetworkLocationCatalog {
    val selectedLocation = ready.selectedLocation?.takeUnless { it.bestAvailable }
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
    return UrnetworkLocationCatalog(
        bestMatchesTitle = stringResource(R.string.urnetwork_location_best_matches),
        regionsTitle = stringResource(R.string.urnetwork_location_regions),
        citiesTitle = stringResource(R.string.urnetwork_location_cities),
        bestMatches = rows("bm", ready.bestMatches) { item ->
            selectedLocation != null &&
                selectedLocation.countryCode == item.location.countryCode &&
                selectedLocation.region == item.location.region &&
                selectedLocation.city == item.location.city
        },
        countries = rows("c", ready.countries) { item ->
            selectedLocation != null &&
                selectedLocation.countryCode == item.location.countryCode &&
                selectedLocation.region == null &&
                selectedLocation.city == null
        },
        regions = rows("r", ready.regions) { item ->
            selectedLocation != null &&
                selectedLocation.countryCode == item.location.countryCode &&
                selectedLocation.region == item.location.region &&
                selectedLocation.city == null
        },
        cities = rows("ct", ready.cities) { item ->
            selectedLocation != null &&
                selectedLocation.countryCode == item.location.countryCode &&
                selectedLocation.city == item.location.city
        },
        header = UrnetworkLocationHeaderState(
            title = stringResource(R.string.urnetwork_location_title),
            searchHint = stringResource(R.string.urnetwork_search_hint),
            query = searchQuery,
            bestAvailable = stringResource(R.string.urnetwork_location_best_available),
            bestSelected = selectedLocation == null,
        ),
        onQueryChange = onSearchQueryChange,
        onSelectBest = { onSelect(null) },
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
