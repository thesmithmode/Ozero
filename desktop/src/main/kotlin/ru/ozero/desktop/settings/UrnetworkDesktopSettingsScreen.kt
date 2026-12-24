package ru.ozero.desktop.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationChoice
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopLocationItem
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow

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
    val visibleServices = services.takeIf { connected && termsAccepted && runtimeSupported }
    val canChoose = runtimeSupported && performanceEditable
    val choose: (UrnetworkDesktopLocationChoice?) -> Unit = {
        locationSaveError = if (onLocationChange(it)) null else it?.id ?: "auto"
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth().testTag("urnetwork_desktop_settings"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("runtime") { UrnetworkRuntimeCard(connection, runtimeSupported) }
        item("terms") { UrnetworkTermsCard(termsAccepted) { showTerms = true } }
        item("balance") { UrnetworkDesktopBalanceCard(visibleServices, connected) }
        item("performance") {
            UrnetworkSettingsCard(desktopString("urnetwork_mode_title")) {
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
            }
        }
        item("shared-traffic") { UrnetworkSharedTrafficCard(visibleServices, connected) }
        item("service") { UrnetworkCheckIpCard() }
        item("location") {
            UrnetworkLocationHeader(
                selectedLocation, visibleServices, connected && runtimeSupported && termsAccepted, canChoose,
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
private fun UrnetworkSharedTrafficCard(services: UrnetworkDesktopServices?, connected: Boolean) {
    UrnetworkSettingsCard(desktopString("urnetwork_shared_traffic_title")) {
        val traffic = services?.sharedTraffic.takeIf { connected }
        when {
            traffic != null -> {
                Text(
                    formatTrafficTotal(traffic.unpaidBytes),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.testTag("urnetwork_shared_traffic_value"),
                )
                if (traffic.stale) Text("Данные не обновлены. Показано последнее значение.")
            }
            !connected -> Text("Подключитесь к URnetwork, чтобы получить данные.")
            services?.sharedTrafficLoad == UrnetworkServiceLoad.ERROR -> Text("Не удалось получить статистику.")
            else -> Text("Загружаем статистику…")
        }
        Text(
            "Неоплаченный трафик по данным сервиса, не локальный трафик ПК. " +
                "Предоставление трафика и история пока недоступны.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun UrnetworkCheckIpCard() {
    val uriHandler = LocalUriHandler.current
    var error by remember { mutableStateOf(false) }
    UrnetworkSettingsCard("Настройки сервиса") {
        TextButton(
            onClick = { error = runCatching { uriHandler.openUri("https://ur.io/ip") }.isFailure },
            modifier = Modifier.fillMaxWidth().testTag("urnetwork_check_ip"),
        ) {
            Text(desktopString("urnetwork_check_ip"))
        }
        Text(
            "Страница показывает IP браузера; его маршрут может отличаться от маршрута URnetwork.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (error) Text("Не удалось открыть страницу.", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun UrnetworkRuntimeCard(
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
) {
    UrnetworkSettingsCard("Состояние встроенного компонента") {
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
    UrnetworkSettingsCard("Условия сервиса") {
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
    UrnetworkSettingsCard(desktopString("urnetwork_location_title")) {
        Text(
            "При следующем подключении: " +
                (selectedLocation?.name ?: desktopString("urnetwork_location_best_available"))
        )
        services?.selectedLocation?.let { Text("Сейчас выбран: ${it.name}") }
        SettingsOptionCard(
            label = desktopString("urnetwork_location_best_available"),
            selected = selectedLocation == null,
            enabled = canChoose,
            onClick = { choose(null) },
            modifier = Modifier.testTag("urnetwork-location-auto"),
        )
        if (connected) {
            OutlinedTextField(
                value = locationQuery,
                onValueChange = { onLocationQueryChange(it.take(100)) },
                label = { Text(desktopString("urnetwork_search_hint")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("urnetwork-location-search"),
            )
            when (services?.locationLoad) {
                null, UrnetworkServiceLoad.LOADING -> Text("Загрузка регионов…")
                UrnetworkServiceLoad.ERROR -> Text(
                    "Не удалось загрузить регионы.",
                    color = MaterialTheme.colorScheme.error
                )
                UrnetworkServiceLoad.READY -> if (services.locations.isEmpty()) Text("Регионы не найдены.")
            }
        } else {
            Text(desktopString("urnetwork_location_connect_first"))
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
    val country = location.countryCode?.let { " · $it" }.orEmpty()
    val providers = item.providers?.let { " · провайдеров: $it" }.orEmpty()
    Column {
        SettingsOptionCard(
            label = location.name + country + providers,
            selected = selectedLocation?.id == location.id,
            enabled = canChoose,
            onClick = { choose(location) },
            modifier = Modifier.testTag("urnetwork-location-" + location.id),
        )
        if (saveError) Text("Не удалось сохранить регион.", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun UrnetworkDesktopBalanceCard(services: UrnetworkDesktopServices?, connected: Boolean) {
    UrnetworkSettingsCard(desktopString("urnetwork_balance_title")) {
        val balance = services?.balance
        when {
            balance != null -> {
                val segments = listOf(
                    balance.used to MaterialTheme.colorScheme.primary,
                    balance.pending to OzeroDesktopPalette.Amber,
                    balance.available to OzeroDesktopPalette.Aqua,
                )
                val total = segments.sumOf { it.first.toDouble() }
                if (total > 0.0) {
                    Row(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))) {
                        segments.filter { it.first > 0 }.forEach { (bytes, color) ->
                            Box(Modifier.weight((bytes / total).toFloat()).height(6.dp).background(color))
                        }
                    }
                }
                listOf(
                    "urnetwork_balance_available" to balance.available,
                    "urnetwork_balance_used" to balance.used,
                    "urnetwork_balance_pending" to balance.pending,
                    "urnetwork_daily_allocation" to balance.start,
                ).forEach { (label, bytes) ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(desktopString(label))
                        Text(formatTrafficTotal(bytes))
                    }
                }
                if (balance.stale) Text("Последние данные: обновление не удалось.")
            }
            services?.balanceLoad == UrnetworkServiceLoad.ERROR -> Text(
                "Не удалось получить баланс.",
                color = MaterialTheme.colorScheme.error
            )
            connected -> Text("Загрузка баланса…")
            else -> Text(desktopString("urnetwork_balance_empty"))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UrnetworkPerformanceControls(
    performance: UrnetworkDesktopPerformanceSettings,
    enabled: Boolean,
    onChange: (UrnetworkDesktopPerformanceSettings) -> Boolean,
) {
    var saveError by remember { mutableStateOf(false) }
    var confirmDirect by remember { mutableStateOf(false) }
    val save: (UrnetworkDesktopPerformanceSettings) -> Unit = { saveError = !onChange(it) }
    val modes = listOf(
        UrnetworkDesktopWindow.AUTO to "urnetwork_mode_auto",
        UrnetworkDesktopWindow.QUALITY to "urnetwork_mode_quality",
        UrnetworkDesktopWindow.SPEED to "urnetwork_mode_speed",
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        modes.forEachIndexed { index, (mode, label) ->
            SegmentedButton(
                selected = performance.window == mode,
                onClick = { save(performance.withWindow(mode)) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                modifier = Modifier.testTag("urnetwork-mode-" + mode.name.lowercase(java.util.Locale.ROOT)),
            ) { Text(desktopString(label)) }
        }
    }
    Text(desktopString("urnetwork_mode_hint"), style = MaterialTheme.typography.bodySmall)
    UrnetworkPerformanceToggle(
        label = desktopString("urnetwork_fixed_ip_size"),
        tag = "urnetwork_toggle_fixed_ip",
        checked = performance.fixedIpSize,
        enabled = enabled,
        onChange = { save(performance.withFixedIp(it)) },
    )
    Text(
        "Один peer вместо пула. При включении в режиме «Авто» будет выбран режим «Веб».",
        style = MaterialTheme.typography.bodySmall,
    )
    UrnetworkPerformanceToggle(
        label = desktopString("urnetwork_enhanced_anonymization"),
        tag = "urnetwork_toggle_enhanced_anonymization",
        checked = !performance.allowDirect,
        enabled = enabled,
        onChange = { anonymous ->
            if (anonymous) save(performance.copy(allowDirect = false)) else confirmDirect = true
        },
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
private fun UrnetworkPerformanceToggle(
    label: String,
    tag: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onChange, modifier = Modifier.testTag(tag), enabled = enabled)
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
private fun UrnetworkSettingsCard(title: String, content: @Composable () -> Unit) {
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
            Text(title, style = MaterialTheme.typography.titleSmall, color = OzeroDesktopPalette.Text)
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
