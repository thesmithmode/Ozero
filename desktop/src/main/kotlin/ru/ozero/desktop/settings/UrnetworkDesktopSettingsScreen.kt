package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import ru.ozero.app.ui.settings.engines.UrnetworkLocationRow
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
    val connected = connection.state in setOf(
        UrnetworkDesktopConnection.State.CONNECTED, UrnetworkDesktopConnection.State.VERIFIED,
    )
    val locationAvailable = connected && termsAccepted && runtimeSupported
    val visibleServices = services.takeIf { locationAvailable }
    val canChoose = runtimeSupported && performanceEditable
    val choose: (UrnetworkDesktopLocationChoice?) -> Unit = {
        locationSaveError = if (onLocationChange(it)) null else it?.id ?: "auto"
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth().testTag("urnetwork_desktop_settings"),
        contentPadding = PaddingValues(16.dp),
    ) {
        item("balance") {
            Box(Modifier.padding(bottom = 12.dp)) { UrnetworkDesktopBalanceCard(visibleServices, connected) }
        }
        if (!locationAvailable) {
            item("connect-first") {
                Box(Modifier.padding(bottom = 12.dp)) {
                    UrnetworkConnectFirstCard(desktopString("urnetwork_location_connect_first"))
                }
            }
        }
        item("runtime") {
            Box(Modifier.padding(bottom = 12.dp)) { UrnetworkRuntimeCard(connection, runtimeSupported) }
        }
        item("terms") {
            Box(Modifier.padding(bottom = 12.dp)) { UrnetworkTermsCard(termsAccepted) { showTerms = true } }
        }
        item("settings") {
            UrnetworkSettingsCard(
                traffic = { UrnetworkSharedTrafficSection(visibleServices, connected) },
                mode = {
                    UrnetworkPerformanceControls(
                        performance = performance ?: UrnetworkDesktopPerformanceSettings(),
                        enabled = canChoose,
                        onChange = onPerformanceChange,
                    )
                    Text(
                        if (connection.state == UrnetworkDesktopConnection.State.STOPPED) {
                            "Настройки применяются перед следующим подключением."
                        } else {
                            "Изменения вступят в силу после переподключения."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                checkIp = { UrnetworkCheckIpSection() },
            )
        }
        item("location") {
            UrnetworkLocationHeader(
                selectedLocation, visibleServices, locationAvailable, canChoose,
                locationQuery, onLocationQueryChange, locationSaveError == "auto", choose,
            )
        }
        if (visibleServices?.locationLoad == UrnetworkServiceLoad.READY) {
            items(visibleServices.locations, key = { it.location.id }) { item ->
                UrnetworkLocationRow(item, selectedLocation, canChoose, locationSaveError == item.location.id, choose)
            }
        }
    }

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
                            "Данные не обновлены. Показано последнее значение.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                !connected -> Text(
                    "Подключитесь к URnetwork, чтобы получить данные.", style = MaterialTheme.typography.bodySmall,
                )
                services?.sharedTrafficLoad == UrnetworkServiceLoad.ERROR -> Text(
                    "Не удалось получить статистику.", style = MaterialTheme.typography.bodySmall,
                )
                else -> Text("Загружаем статистику…", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "Неоплаченный трафик по данным сервиса, не локальный трафик ПК. " +
                    "Предоставление трафика и история пока недоступны.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}

@Composable
private fun UrnetworkCheckIpSection() {
    val uriHandler = LocalUriHandler.current
    var error by remember { mutableStateOf(false) }
    UrnetworkCheckIpRow(
        label = desktopString("urnetwork_check_ip"),
        onClick = { error = runCatching { uriHandler.openUri("https://ur.io/ip") }.isFailure },
        modifier = Modifier.testTag("urnetwork_check_ip"),
    )
    Text(
        "Страница показывает IP браузера; его маршрут может отличаться от маршрута URnetwork.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (error) Text("Не удалось открыть страницу.", color = MaterialTheme.colorScheme.error)
}

@Composable
private fun UrnetworkRuntimeCard(
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
) {
    DesktopUrnetworkInfoCard("Состояние встроенного компонента") {
        Text(
            if (runtimeSupported) {
                "Встроенный runtime доступен на Windows и Linux x64."
            } else {
                "Встроенный runtime поддерживает только Windows и Linux x64; " +
                    "на этой системе он недоступен."
            },
        )
        Text("Сеанс: ${connectionLabel(connection, LocalDesktopSessionStatus.current)}")
        if (connection.failure != null) {
            Text("Ошибка. Подробности смотрите в журнале.", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun UrnetworkTermsCard(termsAccepted: Boolean, onReview: () -> Unit) {
    DesktopUrnetworkInfoCard("Условия сервиса") {
        Text(if (termsAccepted) "Условия подтверждены." else "Условия ещё не подтверждены.")
        if (!termsAccepted) {
            Button(onClick = onReview, modifier = Modifier.testTag("urnetwork_review_terms")) {
                Text("Просмотреть и принять")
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
            "При следующем подключении: " +
                (selectedLocation?.name ?: desktopString("urnetwork_location_best_available"))
        )
        services?.selectedLocation?.let { Text("Сейчас выбран: ${it.name}") }
        UrnetworkLocationRow(
            name = desktopString("urnetwork_location_best_available"),
            flag = "",
            providerCount = 0,
            selected = selectedLocation == null,
            enabled = canChoose,
            onClick = { choose(null) },
            modifier = Modifier.testTag("urnetwork-location-auto"),
        )
        HorizontalDivider(color = ru.ozero.app.ui.theme.OzeroPalette.Line)
        if (connected) {
            when (services?.locationLoad) {
                null, UrnetworkServiceLoad.LOADING -> Text("Загрузка регионов…")
                UrnetworkServiceLoad.ERROR -> Text(
                    "Не удалось загрузить регионы.",
                    color = MaterialTheme.colorScheme.error,
                )
                UrnetworkServiceLoad.READY -> if (services.locations.isEmpty()) Text("Регионы не найдены.")
            }
        }
        if (saveError) Text("Не удалось сохранить регион.", color = MaterialTheme.colorScheme.error)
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
        UrnetworkLocationRow(
            name = location.name,
            flag = flag,
            providerCount = item.providers ?: 0,
            selected = selectedLocation?.id == location.id,
            enabled = canChoose,
            onClick = { choose(location) },
            modifier = Modifier.testTag("urnetwork-location-" + location.id),
        )
        HorizontalDivider(color = ru.ozero.app.ui.theme.OzeroPalette.Line)
        if (saveError) Text("Не удалось сохранить регион.", color = MaterialTheme.colorScheme.error)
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
                if (balance.stale) Text("Последние данные: обновление не удалось.")
            }
            services?.balanceLoad == UrnetworkServiceLoad.ERROR -> Text(
                "Не удалось получить баланс.", color = MaterialTheme.colorScheme.error,
            )
            connected -> Text("Загрузка баланса…")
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
    Text(
        "Один peer вместо пула. При включении в режиме «Авто» будет выбран режим «Веб».",
        style = MaterialTheme.typography.bodySmall,
    )
    if (saveError) Text("Не удалось сохранить настройки режима.", color = MaterialTheme.colorScheme.error)
    if (confirmDirect) {
        AlertDialog(
            onDismissRequest = { confirmDirect = false },
            title = { Text("Разрешить прямой IP?") },
            text = { Text("При отключении усиленной анонимизации провайдер URnetwork может увидеть ваш исходный IP.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDirect = false
                    if (enabled) save(performance.copy(allowDirect = true))
                }, enabled = enabled, modifier = Modifier.testTag("urnetwork_allow_direct_confirm")) {
                    Text("Разрешить")
                }
            },
            dismissButton = { TextButton(onClick = { confirmDirect = false }) { Text("Отмена") } },
        )
    }
}

@Composable
internal fun UrnetworkTermsDialog(onAcceptTerms: () -> Boolean, onDismiss: () -> Unit) {
    var saveError by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text("Условия URnetwork") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "URnetwork использует отдельную учётную запись " +
                        "и сетевой компонент. " +
                        "Продолжая, вы принимаете условия URnetwork.",
                )
                Text(desktopString("urnetwork_consent_warning_body"))
                if (saveError) {
                    Text(
                        "Не удалось сохранить подтверждение условий.",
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
                Text("Принять")
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) { Text("Отмена") }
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
): String = when (snapshot.state) {
    UrnetworkDesktopConnection.State.STOPPED -> "отключён"
    UrnetworkDesktopConnection.State.STARTING -> "подключение"
    UrnetworkDesktopConnection.State.CONNECTED ->
        if (sessionStatus != null) "Проверка подключения…" else "подключён, сквозной трафик не подтверждён"
    UrnetworkDesktopConnection.State.VERIFIED ->
        sessionStatus ?: "подключён, сквозной трафик подтверждён"
    UrnetworkDesktopConnection.State.STOPPING -> "отключение"
    UrnetworkDesktopConnection.State.FAILED -> "ошибка"
}
