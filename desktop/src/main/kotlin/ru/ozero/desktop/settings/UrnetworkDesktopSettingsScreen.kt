package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceCardState
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceDetailsState
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceMessageStyle
import ru.ozero.app.ui.settings.engines.UrnetworkDisconnectedContent
import ru.ozero.app.ui.settings.engines.UrnetworkLoadingContent
import ru.ozero.app.ui.settings.engines.UrnetworkReadyContent
import ru.ozero.app.ui.settings.engines.UrnetworkLocationGroupState
import ru.ozero.app.ui.settings.engines.UrnetworkLocationRowState
import ru.ozero.app.ui.settings.engines.UrnetworkLocationHeaderState
import ru.ozero.app.ui.settings.engines.UrnetworkModeLabels
import ru.ozero.app.ui.settings.engines.UrnetworkProvideState
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsState
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsActions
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
    locationQuery: String = "",
    onLocationQueryChange: (String) -> Unit = {},
    onLocationChange: (UrnetworkDesktopLocationChoice?) -> Boolean = { false },
) {
    var locationSaveError by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val connected = connection.state in setOf(
        UrnetworkDesktopConnection.State.CONNECTED, UrnetworkDesktopConnection.State.VERIFIED,
    )
    val locationAvailable = connected && runtimeSupported
    val visibleServices = services.takeIf { locationAvailable }
    val canChoose = runtimeSupported && performanceEditable
    val choose: (UrnetworkDesktopLocationChoice?) -> Unit = {
        if (canChoose) locationSaveError = if (onLocationChange(it)) null else it?.id ?: "auto"
    }

    val locationItems = visibleServices?.locations.orEmpty()
    val saveErrorLabel = desktopString("ur_location_save_failed")
    val locationRows = locationItems.map { item ->
        val location = item.location
        UrnetworkLocationRowState(
            key = location.id,
            name = location.name,
            flag = location.countryCode?.map { String(Character.toChars(0x1F1E6 + it.code - 'A'.code)) }
                ?.joinToString("").orEmpty(),
            providerCount = item.providers ?: 0,
            selected = selectedLocation?.id == location.id,
            enabled = true,
            testTag = "urnetwork-location-" + location.id,
            error = saveErrorLabel.takeIf { locationSaveError == location.id },
        )
    }
    val (settingsState, settingsActions) = desktopUrnetworkSettingsModel(
        visibleServices, locationAvailable, runtimeSupported,
        performance ?: UrnetworkDesktopPerformanceSettings(), canChoose, onPerformanceChange,
        provideNetwork, onProvideNetworkChange, onOpenSharedTraffic,
    )
    val balanceState = desktopUrnetworkBalanceState(visibleServices, locationAvailable)
    if (locationAvailable) {
        val header = desktopUrnetworkLocationHeaderState(
            selectedLocation, visibleServices, canChoose, locationQuery, locationSaveError == "auto",
        ).copy(bestEnabled = true, next = null, current = null, status = null)
        UrnetworkReadyContent(
            modifier = modifier.testTag("urnetwork_desktop_settings"),
            listState = listState,
            balance = balanceState.copy(
                message = if (balanceState.details == null) desktopString("urnetwork_balance_empty") else null,
                messageStyle = UrnetworkBalanceMessageStyle.SECONDARY,
            ),
            settings = settingsState.copy(
                trafficValue = formatBytes(visibleServices?.sharedTraffic?.unpaidBytes ?: 0L),
                trafficExtra = null, trafficSecondaryColor = true, modeEnabled = true,
                checkIpEnabled = true, checkIpWarning = null,
            ),
            actions = settingsActions,
            header = header,
            groups = if (visibleServices?.locationLoad == UrnetworkServiceLoad.READY) {
                listOf(UrnetworkLocationGroupState(null, locationRows))
            } else emptyList(),
            onQueryChange = { onLocationQueryChange(it.take(100)) },
            onSelectBest = { choose(null) },
            onSelectLocation = { id -> locationItems.firstOrNull { it.location.id == id }?.let { choose(it.location) } },
        )
    } else if (connection.state == UrnetworkDesktopConnection.State.STARTING) {
        UrnetworkLoadingContent(modifier.testTag("urnetwork_desktop_settings"))
    } else {
        UrnetworkDisconnectedContent(
            modifier = modifier.testTag("urnetwork_desktop_settings").fillMaxSize().padding(16.dp),
            balance = balanceState.copy(
                message = if (balanceState.details == null) desktopString("urnetwork_balance_empty") else null,
                messageStyle = UrnetworkBalanceMessageStyle.SECONDARY,
            ),
            connectFirst = desktopString("urnetwork_location_connect_first"),
            settings = settingsState.copy(
                trafficValue = formatBytes(0L), trafficExtra = null, trafficSecondaryColor = true,
                modeEnabled = true, checkIpEnabled = true, checkIpWarning = null,
            ),
            actions = settingsActions,
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun desktopUrnetworkSettingsModel(
    services: UrnetworkDesktopServices?,
    connected: Boolean,
    checkIpEnabled: Boolean,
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
    val traffic = services?.sharedTraffic.takeIf { connected }
    val trafficValue = when {
        traffic != null -> formatTrafficTotal(traffic.unpaidBytes)
        !connected -> desktopString("ur_traffic_unavailable")
        services?.sharedTrafficLoad == UrnetworkServiceLoad.ERROR -> desktopString("ur_traffic_error")
        else -> desktopString("ur_traffic_loading")
    }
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
            trafficValue = trafficValue,
            trafficSecondaryColor = traffic != null,
            trafficExtra = if (traffic?.stale == true) desktopString("ur_traffic_stale") else null,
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
            checkIpEnabled = checkIpEnabled,
            checkIpTag = "urnetwork_check_ip",
            checkIpWarning = desktopString("ur_ip_warning"),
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
private fun desktopUrnetworkLocationHeaderState(
    selectedLocation: UrnetworkDesktopLocationChoice?,
    services: UrnetworkDesktopServices?,
    canChoose: Boolean,
    locationQuery: String,
    saveError: Boolean,
): UrnetworkLocationHeaderState {
    val status = when (services?.locationLoad) {
        null, UrnetworkServiceLoad.LOADING -> desktopString("ur_location_loading")
        UrnetworkServiceLoad.ERROR -> desktopString("ur_location_error")
        UrnetworkServiceLoad.READY -> if (services.locations.isEmpty()) desktopString("ur_location_empty") else null
    }
    return UrnetworkLocationHeaderState(
        title = desktopString("urnetwork_location_title"),
        searchHint = desktopString("urnetwork_search_hint"),
        query = locationQuery,
        bestAvailable = desktopString("urnetwork_location_best_available"),
        bestSelected = selectedLocation == null,
        bestEnabled = canChoose,
        bestTestTag = "urnetwork-location-auto",
        searchTestTag = "urnetwork-location-search",
        next = desktopString("ur_location_next") + ": " +
            (selectedLocation?.name ?: desktopString("urnetwork_location_best_available")),
        current = services?.selectedLocation?.let { "${desktopString("ur_location_current")}: ${it.name}" },
        status = status,
        statusIsError = services?.locationLoad == UrnetworkServiceLoad.ERROR,
        saveError = desktopString("ur_location_save_failed").takeIf { saveError },
    )
}

@Composable
private fun desktopUrnetworkBalanceState(services: UrnetworkDesktopServices?, connected: Boolean): UrnetworkBalanceCardState {
    val balance = services?.balance
    val details = balance?.let {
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
    val message = when {
        balance != null && balance.stale -> desktopString("ur_balance_stale")
        balance != null -> null
        services?.balanceLoad == UrnetworkServiceLoad.ERROR -> desktopString("ur_balance_error")
        connected && services?.balanceLoad != UrnetworkServiceLoad.READY -> desktopString("ur_balance_loading")
        else -> desktopString("urnetwork_balance_empty")
    }
    val messageStyle = when {
        balance != null -> UrnetworkBalanceMessageStyle.NORMAL
        services?.balanceLoad == UrnetworkServiceLoad.ERROR -> UrnetworkBalanceMessageStyle.ERROR
        connected && services?.balanceLoad != UrnetworkServiceLoad.READY -> UrnetworkBalanceMessageStyle.NORMAL
        else -> UrnetworkBalanceMessageStyle.SECONDARY
    }
    return UrnetworkBalanceCardState(
        title = desktopString("urnetwork_balance_title"), details = details,
        message = message, messageStyle = messageStyle,
    )
}
