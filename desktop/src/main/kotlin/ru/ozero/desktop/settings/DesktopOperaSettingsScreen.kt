package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.DesktopUiText
import ru.ozero.desktop.engines.opera.OperaDesktopRegion
import ru.ozero.desktop.engines.opera.OperaDesktopServer
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState
import ru.ozero.desktop.engines.opera.OperaDesktopSelection
import ru.ozero.desktop.engines.opera.OperaServerAddress

internal const val DESKTOP_OPERA_SCROLL_CONTAINER_TAG = "desktop-opera-settings-scroll"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopOperaSettingsScreen(
    region: String,
    selection: String,
    serverAddress: String?,
    serverList: OperaDesktopServerListState,
    autoEnabled: Boolean,
    saveError: String?,
    onAutoEnabledChange: (Boolean) -> Unit,
    onCheckServers: (region: String) -> Unit,
    onSave: (region: String, selection: String, serverAddress: String?) -> Boolean,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    var selectedRegion by remember(region) { mutableStateOf(region) }
    var selectedMode by remember(selection) { mutableStateOf(selection) }
    val parsedServer = remember(serverAddress) {
        serverAddress?.let { runCatching { OperaServerAddress.parse(it) }.getOrNull() }
    }
    var hostText by remember(serverAddress) { mutableStateOf(parsedServer?.host.orEmpty()) }
    var ipv4Text by remember(serverAddress) { mutableStateOf(parsedServer?.ipv4.orEmpty()) }
    var portText by remember(serverAddress) { mutableStateOf(parsedServer?.port?.toString().orEmpty()) }
    var validationError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier.fillMaxWidth()
            .testTag(DESKTOP_OPERA_SCROLL_CONTAINER_TAG)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(DesktopUiText.operaSettingsTitle, style = MaterialTheme.typography.titleLarge)
        Text(
            "Выберите регион и алгоритм, затем укажите адрес сервера Opera. Адрес сервера будет " +
                "исключён из VPN-маршрута.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(DesktopUiText.operaAutoModeLabel, modifier = Modifier.weight(1f))
            Switch(checked = autoEnabled, onCheckedChange = onAutoEnabledChange)
        }
        HorizontalDivider()
        Text("Регион", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperaDesktopRegion.entries.forEach { option ->
                FilterChip(
                    selected = selectedRegion == option.name,
                    onClick = { selectedRegion = option.name },
                    label = { Text(option.displayNameRu()) },
                )
            }
        }
        Text("Выбор сервера", style = MaterialTheme.typography.titleMedium)
        FilterChip(
            selected = serverAddress == null,
            onClick = {
                if (onSave(selectedRegion, selectedMode, null)) {
                    hostText = ""
                    ipv4Text = ""
                    portText = ""
                    validationError = null
                }
            },
            label = { Text("Автовыбор") },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperaDesktopSelection.entries.forEach { option ->
                FilterChip(
                    selected = selectedMode == option.name,
                    onClick = { selectedMode = option.name },
                    label = { Text(option.displayNameRu()) },
                )
            }
        }
        OperaServerCatalogControls(
            region = selectedRegion,
            serverAddress = serverAddress,
            serverList = serverList,
            onCheckServers = onCheckServers,
            onSelectAddress = { address -> onSave(selectedRegion, selectedMode, address) },
        )
        OutlinedTextField(
            value = hostText,
            onValueChange = {
                hostText = it
                validationError = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Имя сервера") },
            placeholder = { Text(DesktopUiText.operaHostPlaceholder) },
            singleLine = true,
        )
        OutlinedTextField(
            value = ipv4Text,
            onValueChange = {
                ipv4Text = it
                validationError = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("IPv4-адрес") },
            placeholder = { Text("192.0.2.1") },
            singleLine = true,
        )
        OutlinedTextField(
            value = portText,
            onValueChange = {
                portText = it
                validationError = null
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Порт") },
            placeholder = { Text("443") },
            singleLine = true,
        )
        (validationError ?: saveError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            onClick = {
                val fieldsBlank = hostText.isBlank() && ipv4Text.isBlank() && portText.isBlank()
                val address = if (fieldsBlank) {
                    null
                } else {
                    runCatching { OperaServerAddress.fromFields(hostText, ipv4Text, portText) }
                        .getOrElse {
                            validationError = "Проверьте сервер, IPv4 и порт (1–65535)."
                            return@Button
                        }
                        .toStoredValue()
                }
                onSave(selectedRegion, selectedMode, address)
            },
        ) {
            Text("Сохранить")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OperaServerCatalogControls(
    region: String,
    serverAddress: String?,
    serverList: OperaDesktopServerListState,
    onCheckServers: (region: String) -> Unit,
    onSelectAddress: (address: String?) -> Unit,
) {
    val loadingSelectedRegion = serverList.loading && serverList.region == region
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(modifier = Modifier.align(Alignment.CenterVertically)) {
            Text("Серверы региона", style = MaterialTheme.typography.titleMedium)
            Text("Загрузка списка не измеряет задержку серверов.", style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = { onCheckServers(region) }, enabled = !loadingSelectedRegion) {
            Text(if (loadingSelectedRegion) "Проверяем серверы…" else "Загрузить список серверов")
        }
    }
    OperaServerCatalogResults(
        region = region,
        serverAddress = serverAddress,
        state = serverList,
        onSelectAddress = onSelectAddress,
    )
}

@Composable
private fun OperaServerCatalogResults(
    region: String,
    serverAddress: String?,
    state: OperaDesktopServerListState,
    onSelectAddress: (address: String?) -> Unit,
) {
    when {
        state.loading && state.region == region -> {
            Text("Проверяем серверы выбранного региона…")
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        state.region == region && state.failed -> Text(
            "Не удалось получить список серверов. Можно сохранить адрес вручную или повторить проверку.",
            color = MaterialTheme.colorScheme.error,
        )
        state.region == region && state.servers.isEmpty() -> Text("В этом регионе серверы не найдены.")
        state.region == region -> OperaServerRows(serverAddress, state.servers, onSelectAddress)
    }
}

@Composable
private fun OperaServerRows(
    serverAddress: String?,
    servers: List<OperaDesktopServer>,
    onSelectAddress: (address: String?) -> Unit,
) {
    val groups = servers.groupBy { it.countryName.ifBlank { it.countryCode } }
    groups.entries.sortedWith(
        compareByDescending<Map.Entry<String, List<OperaDesktopServer>>> { it.value.size }.thenBy { it.key },
    ).forEach { (country, countryServers) ->
        Text("$country (${countryServers.size})", style = MaterialTheme.typography.titleSmall)
        countryServers.forEach { server ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .selectable(
                        selected = serverAddress == server.selection,
                        role = Role.RadioButton,
                        onClick = { onSelectAddress(server.selection) },
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = serverAddress == server.selection,
                    onClick = null,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(server.host.ifBlank { server.address }, style = MaterialTheme.typography.bodyMedium)
                    Text(server.address, style = MaterialTheme.typography.bodySmall)
                }
            }
            HorizontalDivider()
        }
    }
}

private fun OperaDesktopRegion.displayNameRu(): String = when (this) {
    OperaDesktopRegion.EU -> "Европа"
    OperaDesktopRegion.AS -> "Азия"
    OperaDesktopRegion.AM -> "Америка"
}

private fun OperaDesktopSelection.displayNameRu(): String = when (this) {
    OperaDesktopSelection.FIRST -> "Первый доступный"
    OperaDesktopSelection.RANDOM -> "Случайный"
    OperaDesktopSelection.FASTEST -> "Самый быстрый"
}
