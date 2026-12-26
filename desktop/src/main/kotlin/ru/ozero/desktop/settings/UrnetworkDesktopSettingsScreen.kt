package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceDetails
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceFrame
import ru.ozero.app.ui.settings.engines.UrnetworkCheckIpRow
import ru.ozero.app.ui.settings.engines.UrnetworkConnectFirstCard
import ru.ozero.app.ui.settings.engines.UrnetworkDisconnectedContent
import ru.ozero.app.ui.settings.engines.UrnetworkLocationListItem
import ru.ozero.app.ui.settings.engines.UrnetworkLocationScreen
import ru.ozero.app.ui.settings.engines.UrnetworkLocationSearch
import ru.ozero.app.ui.settings.engines.UrnetworkLocationTitle
import ru.ozero.app.ui.settings.engines.UrnetworkModeLabels
import ru.ozero.app.ui.settings.engines.UrnetworkModeSection
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsCard
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficRow
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationItem
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad

@Composable
internal fun UrnetworkDesktopSettingsScreen(
    termsAccepted: Boolean,
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
    onAcceptTerms: () -> Boolean,
    modifier: Modifier = Modifier,
    performance: UrnetworkDesktopPerformanceSettings? = null,
    performanceEditable: Boolean = runtimeSupported,
    onPerformanceChange: (UrnetworkDesktopPerformanceSettings) -> Boolean = { false },
    services: UrnetworkDesktopServices? = null,
    selectedLocation: UrnetworkDesktopLocationChoice? = null,
    locationQuery: String = "",
    onLocationQueryChange: (String) -> Unit = {},
    onLocationChange: (UrnetworkDesktopLocationChoice?) -> Boolean = { false },
) {
    var showTerms by remember { mutableStateOf(false) }
    var locationSaveError by remember { mutableStateOf<String?>(null) }
    var previousTerms by remember { mutableStateOf(termsAccepted) }
    val listState = rememberLazyListState()
    LaunchedEffect(termsAccepted) {
        if (termsAccepted && !previousTerms) listState.scrollToItem(0)
        previousTerms = termsAccepted
    }
    val connected = connection.state in setOf(
        UrnetworkDesktopConnection.State.CONNECTED, UrnetworkDesktopConnection.State.VERIFIED,
    )
    val locationAvailable = connected && termsAccepted && runtimeSupported
    val visibleServices = services.takeIf { locationAvailable }
    val canChoose = runtimeSupported && performanceEditable
    val choose: (UrnetworkDesktopLocationChoice?) -> Unit = {
        locationSaveError = if (onLocationChange(it)) null else it?.id ?: "auto"
    }

    val needsRuntimeAttention = !runtimeSupported ||
        connection.failure != null ||
        connection.state == UrnetworkDesktopConnection.State.FAILED
    val settingsContent: @Composable () -> Unit = {
        UrnetworkSettingsCard(
            traffic = { UrnetworkSharedTrafficSection(visibleServices, locationAvailable) },
            mode = {
                UrnetworkPerformanceControls(
                    performance = performance ?: UrnetworkDesktopPerformanceSettings(),
                    enabled = canChoose,
                    onChange = onPerformanceChange,
                )
            },
            checkIp = { UrnetworkCheckIpSection(enabled = termsAccepted && runtimeSupported) },
        )
    }
    UrnetworkLocationScreen(
        modifier = modifier.testTag("urnetwork_desktop_settings"),
        listState = listState,
        contentPadding = PaddingValues(16.dp),
        before = {
            if (!termsAccepted) {
                item("terms") {
                    Box(Modifier.padding(bottom = 12.dp).testTag("urnetwork_terms_card")) {
                        UrnetworkTermsCard(false) { showTerms = true }
                    }
                }
            }
            if (needsRuntimeAttention) {
                item("runtime") {
                    Box(Modifier.padding(bottom = 12.dp).testTag("urnetwork_runtime_card")) {
                        UrnetworkRuntimeCard(connection, runtimeSupported)
                    }
                }
            }
        },
        balance = {
            Box(Modifier.padding(bottom = 12.dp)) { UrnetworkDesktopBalanceCard(visibleServices, locationAvailable) }
        },
        settings = settingsContent,
        disconnected = if (!locationAvailable) {
            {
                UrnetworkDisconnectedContent(
                    balance = { UrnetworkDesktopBalanceCard(visibleServices, locationAvailable) },
                    connectFirst = { UrnetworkConnectFirstCard(desktopString("urnetwork_location_connect_first")) },
                    settings = settingsContent,
                )
            }
        } else {
            null
        },
        locations = {
            if (locationAvailable) {
                item("location") {
                    UrnetworkLocationHeader(
                        selectedLocation, visibleServices, true, canChoose,
                        locationQuery, onLocationQueryChange, locationSaveError == "auto", choose,
                    )
                }
                if (visibleServices?.locationLoad == UrnetworkServiceLoad.READY) {
                    items(visibleServices.locations, key = { it.location.id }) { item ->
                        UrnetworkLocationRow(
                            item, selectedLocation, canChoose, locationSaveError == item.location.id, choose,
                        )
                    }
                }
            }
        },
        after = {
            if (termsAccepted) {
                item("terms") {
                    Box(Modifier.padding(top = 12.dp).testTag("urnetwork_terms_card")) {
                        UrnetworkTermsCard(true) { showTerms = true }
                    }
                }
            }
        },
    )

    if (showTerms) {
        UrnetworkTermsDialog(onAcceptTerms, onDismiss = { showTerms = false })
    }
}

@Composable
private fun UrnetworkSharedTrafficSection(services: UrnetworkDesktopServices?, connected: Boolean) {
    UrnetworkSharedTrafficRow(
        title = desktopString("urnetwork_shared_traffic_title"),
        value = {
            val traffic = services?.sharedTraffic.takeIf { connected }
            when {
                traffic != null -> {
                    Text(
                        formatTrafficTotal(traffic.unpaidBytes),
                        style = MaterialTheme.typography.bodySmall,
                        color = ru.ozero.app.ui.theme.OzeroPalette.Text2,
                        modifier = Modifier.testTag("urnetwork_shared_traffic_value"),
                    )
                    if (traffic.stale) {
                        Text(
                            desktopString("ur_traffic_stale"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                !connected -> Text(
                    desktopString("ur_traffic_unavailable"), style = MaterialTheme.typography.bodySmall,
                )
                services?.sharedTrafficLoad == UrnetworkServiceLoad.ERROR -> Text(
                    desktopString("ur_traffic_error"), style = MaterialTheme.typography.bodySmall,
                )
                else -> Text(desktopString("ur_traffic_loading"), style = MaterialTheme.typography.bodySmall)
            }
        },
    )
}

@Composable
private fun UrnetworkCheckIpSection(enabled: Boolean) {
    val uriHandler = LocalUriHandler.current
    var error by remember { mutableStateOf(false) }
    UrnetworkCheckIpRow(
        label = desktopString("urnetwork_check_ip"),
        onClick = { error = runCatching { uriHandler.openUri("https://ur.io/ip") }.isFailure },
        modifier = Modifier.testTag("urnetwork_check_ip"),
        enabled = enabled,
    )
    Text(
        desktopString("ur_ip_warning"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (error) Text(desktopString("ur_open_failed"), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun UrnetworkRuntimeCard(
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
) {
    DesktopUrnetworkInfoCard(desktopString("ur_runtime_title")) {
        Text(
            if (runtimeSupported) {
                desktopString("ur_runtime_ok")
            } else {
                desktopString("ur_runtime_unsupported")
            },
        )
        val session = connectionLabel(connection, LocalDesktopSessionStatus.current, LocalDesktopLanguageTag.current)
        Text("${desktopString("ur_session")}: $session")
        Text(desktopString("ur_traffic_explanation"), style = MaterialTheme.typography.bodySmall)
        Text(desktopString("ur_fixed_hint"), style = MaterialTheme.typography.bodySmall)
        val applyLabel = if (connection.state == UrnetworkDesktopConnection.State.STOPPED) {
            "ur_apply_next"
        } else {
            "ur_reconnect"
        }
        Text(desktopString(applyLabel), style = MaterialTheme.typography.bodySmall)
        if (connection.failure != null) {
            Text(desktopString("ur_runtime_failed"), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun UrnetworkTermsCard(termsAccepted: Boolean, onReview: () -> Unit) {
    DesktopUrnetworkInfoCard(desktopString("ur_terms_title")) {
        Text(if (termsAccepted) desktopString("ur_terms_accepted") else desktopString("ur_terms_missing"))
        if (!termsAccepted) {
            Button(onClick = onReview, modifier = Modifier.testTag("urnetwork_review_terms")) {
                Text(desktopString("ur_terms_review"))
            }
        }
    }
}

@Composable
private fun UrnetworkLocationHeader(
    selectedLocation: UrnetworkDesktopLocationChoice?,
    services: UrnetworkDesktopServices?,
    connected: Boolean,
    canChoose: Boolean,
    locationQuery: String,
    onLocationQueryChange: (String) -> Unit,
    saveError: Boolean,
    choose: (UrnetworkDesktopLocationChoice?) -> Unit,
) {
    Column {
        UrnetworkLocationTitle(desktopString("urnetwork_location_title"))
        if (connected) {
            UrnetworkLocationSearch(
                query = locationQuery,
                hint = desktopString("urnetwork_search_hint"),
                onQueryChange = { onLocationQueryChange(it.take(100)) },
                modifier = Modifier.testTag("urnetwork-location-search"),
            )
        }
        Text(
            desktopString("ur_location_next") + ": " +
                (selectedLocation?.name ?: desktopString("urnetwork_location_best_available")),
        )
        services?.selectedLocation?.let { Text("${desktopString("ur_location_current")}: ${it.name}") }
        UrnetworkLocationListItem(
            name = desktopString("urnetwork_location_best_available"),
            flag = "",
            providerCount = 0,
            selected = selectedLocation == null,
            enabled = canChoose,
            onClick = { choose(null) },
            modifier = Modifier.testTag("urnetwork-location-auto"),
        )
        if (connected) {
            when (services?.locationLoad) {
                null, UrnetworkServiceLoad.LOADING -> Text(desktopString("ur_location_loading"))
                UrnetworkServiceLoad.ERROR -> Text(
                    desktopString("ur_location_error"),
                    color = MaterialTheme.colorScheme.error,
                )
                UrnetworkServiceLoad.READY -> if (services.locations.isEmpty()) Text(desktopString("ur_location_empty"))
            }
        }
        if (saveError) Text(desktopString("ur_location_save_failed"), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun UrnetworkLocationRow(
    item: UrnetworkDesktopLocationItem,
    selectedLocation: UrnetworkDesktopLocationChoice?,
    canChoose: Boolean,
    saveError: Boolean,
    choose: (UrnetworkDesktopLocationChoice?) -> Unit,
) {
    val location = item.location
    val flag = location.countryCode?.map { String(Character.toChars(0x1F1E6 + it.code - 'A'.code)) }
        ?.joinToString("").orEmpty()
    Column {
        UrnetworkLocationListItem(
            name = location.name,
            flag = flag,
            providerCount = item.providers ?: 0,
            selected = selectedLocation?.id == location.id,
            enabled = canChoose,
            onClick = { choose(location) },
            modifier = Modifier.testTag("urnetwork-location-" + location.id),
        )
        if (saveError) Text(desktopString("ur_location_save_failed"), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun UrnetworkDesktopBalanceCard(services: UrnetworkDesktopServices?, connected: Boolean) {
    UrnetworkBalanceFrame(title = desktopString("urnetwork_balance_title")) {
        val balance = services?.balance
        when {
            balance != null -> {
                val total = (balance.used.toDouble() + balance.pending.toDouble() + balance.available.toDouble())
                    .coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
                UrnetworkBalanceDetails(
                    usedBytes = balance.used,
                    pendingBytes = balance.pending,
                    availableBytes = balance.available,
                    totalBytes = total,
                    usedLabel = desktopString("urnetwork_balance_used"),
                    pendingLabel = desktopString("urnetwork_balance_pending"),
                    availableLabel = desktopString("urnetwork_balance_available"),
                    dailyLabel = desktopString("urnetwork_daily_allocation"),
                    usedValue = formatTrafficTotal(balance.used),
                    pendingValue = formatTrafficTotal(balance.pending),
                    availableValue = formatTrafficTotal(balance.available),
                    dailyValue = formatTrafficTotal(balance.start),
                )
                if (balance.stale) Text(desktopString("ur_balance_stale"))
            }
            services?.balanceLoad == UrnetworkServiceLoad.ERROR -> Text(
                desktopString("ur_balance_error"), color = MaterialTheme.colorScheme.error,
            )
            connected && services?.balanceLoad != UrnetworkServiceLoad.READY ->
                Text(desktopString("ur_balance_loading"))
            else -> Text(
                desktopString("urnetwork_balance_empty"),
                style = MaterialTheme.typography.bodySmall,
                color = ru.ozero.app.ui.theme.OzeroPalette.Text2,
            )
        }
    }
}

@Composable
private fun UrnetworkPerformanceControls(
    performance: UrnetworkDesktopPerformanceSettings,
    enabled: Boolean,
    onChange: (UrnetworkDesktopPerformanceSettings) -> Boolean,
) {
    var saveError by remember { mutableStateOf(false) }
    var confirmDirect by remember { mutableStateOf(false) }
    val save: (UrnetworkDesktopPerformanceSettings) -> Unit = { saveError = !onChange(it) }
    UrnetworkModeSection(
        selected = performance.window.name.lowercase(java.util.Locale.ROOT),
        fixedIp = performance.fixedIpSize,
        allowDirect = performance.allowDirect,
        labels = UrnetworkModeLabels(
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
        enabled = enabled,
        modeTestTagPrefix = "urnetwork-mode-",
        switchTagsOnControl = true,
        onSelect = { mode ->
            val window = UrnetworkDesktopWindow.valueOf(mode.uppercase(java.util.Locale.ROOT))
            save(performance.withWindow(window))
        },
        onToggleFixedIp = { save(performance.withFixedIp(it)) },
        onToggleAllowDirect = { allow ->
            if (allow) confirmDirect = true else save(performance.copy(allowDirect = false))
        },
    )
    if (saveError) Text(desktopString("ur_mode_save_failed"), color = MaterialTheme.colorScheme.error)
    if (confirmDirect) {
        AlertDialog(
            onDismissRequest = { confirmDirect = false },
            title = { Text(desktopString("ur_direct_title")) },
            text = { Text(desktopString("ur_direct_warning")) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDirect = false
                    if (enabled) save(performance.copy(allowDirect = true))
                }, enabled = enabled, modifier = Modifier.testTag("urnetwork_allow_direct_confirm")) {
                    Text(desktopString("ur_allow"))
                }
            },
            dismissButton = { TextButton(onClick = { confirmDirect = false }) { Text(desktopString("ur_cancel")) } },
        )
    }
}

@Composable
internal fun UrnetworkTermsDialog(onAcceptTerms: () -> Boolean, onDismiss: () -> Unit) {
    var saveError by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text(desktopString("ur_terms_dialog")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    desktopString("ur_terms_description"),
                )
                Text(desktopString("urnetwork_consent_warning_body"))
                if (saveError) {
                    Text(
                        desktopString("ur_terms_save_failed"),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    saveError = !onAcceptTerms()
                    if (!saveError) onDismiss()
                },
                modifier = Modifier.testTag("urnetwork_accept_terms"),
            ) {
                Text(desktopString("ur_accept"))
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) { Text(desktopString("ur_cancel")) }
        },
    )
}

@Composable
private fun DesktopUrnetworkInfoCard(title: String?, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = OzeroDesktopPalette.Bg1,
            contentColor = OzeroDesktopPalette.Text2,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (title != null) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = OzeroDesktopPalette.Text)
            }
            ProvideTextStyle(MaterialTheme.typography.bodyMedium, content)
        }
    }
}

private fun connectionLabel(
    snapshot: UrnetworkDesktopConnection.Snapshot,
    sessionStatus: String?,
    languageTag: String,
): String {
    fun label(key: String) = DesktopStrings.get(key, languageTag)
    return when (snapshot.state) {
        UrnetworkDesktopConnection.State.STOPPED -> label("ur_state_stopped")
        UrnetworkDesktopConnection.State.STARTING -> label("ur_state_starting")
        UrnetworkDesktopConnection.State.CONNECTED ->
            if (sessionStatus != null) label("ur_state_checking") else label("ur_state_unverified")
        UrnetworkDesktopConnection.State.VERIFIED -> sessionStatus?.let { localizedSessionStatus(it, languageTag) }
            ?: label("ur_state_verified")
        UrnetworkDesktopConnection.State.STOPPING -> label("ur_state_stopping")
        UrnetworkDesktopConnection.State.FAILED -> label("ur_state_failed")
    }
}

private fun localizedSessionStatus(status: String, languageTag: String): String {
    val key = when (status) {
        "Интернет проверен при запуске" -> "ur_status_confirmed"
        "Ошибка соединения" -> "ur_status_failed"
        "Восстановление: проверка сети…" -> "ur_status_recovering"
        "Проверка подключения…" -> "ur_state_checking"
        "Доступ в интернет не подтверждён" -> "ur_status_unconfirmed"
        "Локальный режим · без внешнего VPN" -> "ur_status_local"
        else -> return status
    }
    return DesktopStrings.get(key, languageTag)
}
