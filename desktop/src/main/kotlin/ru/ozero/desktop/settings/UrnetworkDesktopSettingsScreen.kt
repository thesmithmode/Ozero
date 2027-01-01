package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceCardState
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceDetailsState
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceMessageStyle
import ru.ozero.app.ui.settings.engines.UrnetworkLocationCatalog
import ru.ozero.app.ui.settings.engines.UrnetworkLocationHeaderState
import ru.ozero.app.ui.settings.engines.UrnetworkLocationRowState
import ru.ozero.app.ui.settings.engines.UrnetworkModeLabels
import ru.ozero.app.ui.settings.engines.UrnetworkProvideState
import ru.ozero.app.ui.settings.engines.UrnetworkScreenData
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsActions
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsState
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad

@Composable
internal fun UrnetworkDesktopSettingsScreen(
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
    modifier: Modifier = Modifier,
    performance: UrnetworkDesktopPerformanceSettings? = null,
    performanceEditable: Boolean = runtimeSupported,
    onPerformanceChange: (UrnetworkDesktopPerformanceSettings) -> Boolean = { false },
    provideNetwork: UrnetworkDesktopProvideNetwork = UrnetworkDesktopProvideNetwork.WIFI,
    onProvideNetworkChange: (UrnetworkDesktopProvideNetwork) -> Boolean = { false },
    onOpenSharedTraffic: () -> Unit = {},
    services: UrnetworkDesktopServices? = null,
    selectedLocation: UrnetworkDesktopLocationChoice? = null,
    locationQuery: UrnetworkDesktopLocationQuery = UrnetworkDesktopLocationQuery(),
    onLocationChange: (UrnetworkDesktopLocationChoice?) -> Boolean = { false },
    onBack: () -> Unit = {},
) {
    var locationSaveError by remember { mutableStateOf<String?>(null) }
    val connected = connection.state in setOf(
        UrnetworkDesktopConnection.State.CONNECTED, UrnetworkDesktopConnection.State.VERIFIED,
    )
    val locationAvailable = connected && runtimeSupported
    val visibleServices = services.takeIf { locationAvailable }
    val canChoose = runtimeSupported && performanceEditable
    val choose: (UrnetworkDesktopLocationChoice?) -> Unit = {
        if (canChoose) locationSaveError = if (onLocationChange(it)) null else it?.id ?: "auto"
    }

    val (settingsState, settingsActions) = desktopUrnetworkSettingsModel(
        visibleServices,
        performance ?: UrnetworkDesktopPerformanceSettings(), canChoose, onPerformanceChange,
        provideNetwork, onProvideNetworkChange, onOpenSharedTraffic,
    )
    UrnetworkSettingsScreen(
        modifier = modifier,
        contentModifier = Modifier.testTag("urnetwork_desktop_settings"),
        title = desktopString("urnetwork_settings_title"),
        connectFirst = desktopString("urnetwork_location_connect_first"),
        backLabel = desktopString("settings_back"),
        onBack = onBack,
        data = if (connection.state == UrnetworkDesktopConnection.State.STARTING) {
            null
        } else {
            UrnetworkScreenData(
                balance = desktopUrnetworkBalanceState(visibleServices),
                settings = settingsState,
                actions = settingsActions,
                locations = if (locationAvailable) {
                    desktopLocationCatalog(
                        visibleServices, selectedLocation, locationQuery.value, locationSaveError,
                        locationQuery.onChange, choose,
                    )
                } else {
                    null
                },
            )
        },
    )
}

@Composable
private fun desktopLocationCatalog(
    services: UrnetworkDesktopServices?,
    selectedLocation: UrnetworkDesktopLocationChoice?,
    locationQuery: String,
    locationSaveError: String?,
    onLocationQueryChange: (String) -> Unit,
    choose: (UrnetworkDesktopLocationChoice?) -> Unit,
): UrnetworkLocationCatalog {
    val locationItems = services?.takeIf { it.locationLoad == UrnetworkServiceLoad.READY }?.locations.orEmpty()
    val saveErrorLabel = desktopString("ur_location_save_failed")
    val rows = locationItems.groupBy { if (it.bestMatch) "best" else it.location.type }
    fun locations(group: String) = rows[group].orEmpty().map { item ->
        val location = item.location
        UrnetworkLocationRowState(
            key = location.id,
            name = location.name,
            flag = location.countryCode?.map { String(Character.toChars(0x1F1E6 + it.code - 'A'.code)) }
                ?.joinToString("").orEmpty(),
            providerCount = item.providers ?: 0,
            selected = selectedLocation?.id == location.id,
            isStable = item.isStable,
            isStrongPrivacy = item.isStrongPrivacy,
            testTag = "urnetwork-location-" + location.id,
            error = saveErrorLabel.takeIf { locationSaveError == location.id },
        )
    }
    return UrnetworkLocationCatalog(
        header = UrnetworkLocationHeaderState(
            title = desktopString("urnetwork_location_title"),
            searchHint = desktopString("urnetwork_search_hint"),
            query = locationQuery,
            bestAvailable = desktopString("urnetwork_location_best_available"),
            bestSelected = selectedLocation == null,
            bestTestTag = "urnetwork-location-auto",
            searchTestTag = "urnetwork-location-search",
            saveError = saveErrorLabel.takeIf { locationSaveError == "auto" },
        ),
        bestMatchesTitle = desktopString("urnetwork_location_best_matches"),
        regionsTitle = desktopString("urnetwork_location_regions"),
        citiesTitle = desktopString("urnetwork_location_cities"),
        bestMatches = locations("best"),
        countries = locations("country"),
        regions = locations("region"),
        cities = locations("city"),
        onQueryChange = { onLocationQueryChange(it.take(100)) },
        onSelectBest = { choose(null) },
        onSelectLocation = { id ->
            locationItems.firstOrNull { it.location.id == id }?.let { choose(it.location) }
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun desktopUrnetworkSettingsModel(
    services: UrnetworkDesktopServices?,
    performance: UrnetworkDesktopPerformanceSettings,
    enabled: Boolean,
    onChange: (UrnetworkDesktopPerformanceSettings) -> Boolean,
    provideNetwork: UrnetworkDesktopProvideNetwork,
    onProvideNetworkChange: (UrnetworkDesktopProvideNetwork) -> Boolean,
    onOpenSharedTraffic: () -> Unit,
): Pair<UrnetworkSettingsState, UrnetworkSettingsActions> {
    var saveError by remember { mutableStateOf(false) }
    var openError by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current
    val traffic = services?.sharedTraffic
    val save: (UrnetworkDesktopPerformanceSettings) -> Unit = { if (enabled) saveError = !onChange(it) }
    val state = UrnetworkSettingsState(
        provide = UrnetworkProvideState(
            title = desktopString("urnetwork_provide_title"),
            modeTitle = desktopString("urnetwork_provide_network_mode_title"),
            description = null,
            choices = listOf(
                UrnetworkDesktopProvideNetwork.WIFI.name to desktopString("ur_unmetered_network"),
                UrnetworkDesktopProvideNetwork.ALL.name to desktopString("ur_any_network"),
            ),
            selected = provideNetwork.name,
        ),
        trafficTitle = desktopString("urnetwork_shared_traffic_title"),
        trafficValue = formatBytes(traffic?.unpaidBytes ?: 0L),
        trafficTag = if (traffic != null) "urnetwork_shared_traffic_value" else null,
        modeLabels = UrnetworkModeLabels(
            title = desktopString("urnetwork_mode_title"),
            choices = listOf(
                "auto" to desktopString("urnetwork_mode_auto"),
                "quality" to desktopString("urnetwork_mode_quality"),
                "speed" to desktopString("urnetwork_mode_speed"),
            ),
            hint = desktopString("urnetwork_mode_hint"),
            fixedIp = desktopString("urnetwork_fixed_ip_size"),
            enhancedAnonymization = desktopString("urnetwork_enhanced_anonymization"),
        ),
        selectedMode = performance.window.name.lowercase(java.util.Locale.ROOT),
        fixedIp = performance.fixedIpSize,
        allowDirect = performance.allowDirect,
        modeEnabled = enabled,
        modeTagPrefix = "urnetwork-mode-",
        switchTagsOnControl = true,
        modeError = if (saveError) desktopString("ur_mode_save_failed") else null,
        checkIpLabel = desktopString("urnetwork_check_ip"),
        checkIpTag = "urnetwork_check_ip",
        checkIpError = if (openError) desktopString("ur_open_failed") else null,
    )
    val actions = UrnetworkSettingsActions(
        selectProvide = { saveError = !onProvideNetworkChange(UrnetworkDesktopProvideNetwork.valueOf(it)) },
        openTraffic = onOpenSharedTraffic,
        selectMode = { mode ->
            save(performance.withWindow(UrnetworkDesktopWindow.valueOf(mode.uppercase(java.util.Locale.ROOT))))
        },
        toggleFixedIp = { save(performance.withFixedIp(it)) },
        toggleAllowDirect = { allow -> if (enabled) save(performance.copy(allowDirect = allow)) },
        checkIp = { openError = runCatching { uriHandler.openUri("https://ur.io/ip") }.isFailure },
    )
    return state to actions
}

@Composable
private fun desktopUrnetworkBalanceState(
    services: UrnetworkDesktopServices?,
): UrnetworkBalanceCardState {
    val balance = services?.balance
    val failed = services?.balanceLoad == UrnetworkServiceLoad.ERROR || balance?.stale == true
    val details = balance?.takeUnless { failed }?.let {
        UrnetworkBalanceDetailsState(
            usedBytes = it.used, pendingBytes = it.pending, availableBytes = it.available,
            totalBytes = (it.used.toDouble() + it.pending.toDouble() + it.available.toDouble())
                .coerceAtMost(Long.MAX_VALUE.toDouble()).toLong(),
            usedLabel = desktopString("urnetwork_balance_used"),
            pendingLabel = desktopString("urnetwork_balance_pending"),
            availableLabel = desktopString("urnetwork_balance_available"),
            dailyLabel = desktopString("urnetwork_daily_allocation"),
            usedValue = formatBytes(it.used), pendingValue = formatBytes(it.pending),
            availableValue = formatBytes(it.available), dailyValue = formatBytes(it.start),
        )
    }
    return UrnetworkBalanceCardState(
        title = desktopString("urnetwork_balance_title"),
        details = details,
        message = when {
            failed -> desktopString("urnetwork_balance_error", desktopString("error_generic"))
            details == null -> desktopString("urnetwork_balance_empty")
            else -> null
        },
        messageStyle = UrnetworkBalanceMessageStyle.SECONDARY,
    )
}
