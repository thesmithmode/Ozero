package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.app.ui.settings.SettingsToggle
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnRuntimeKind
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal const val DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX = "desktop-gfvpn-node-"

/** Connection status, action and label for gfVPN v2. */
internal data class DesktopGfVpnPresentation(val status: String, val connectAction: Boolean?, val label: String)

internal fun desktopGfVpnPresentation(state: DesktopVpnController.State): DesktopGfVpnPresentation = when (state) {
    DesktopVpnController.State.STOPPED -> DesktopGfVpnPresentation("Отключено", true, "Подключить gfVPN")
    DesktopVpnController.State.STARTING -> DesktopGfVpnPresentation("Подключение…", null, "Подключение…")
    DesktopVpnController.State.ACTIVE_UNVERIFIED ->
        DesktopGfVpnPresentation("Проверка подключения…", false, "Отключить gfVPN")
    DesktopVpnController.State.VERIFIED ->
        DesktopGfVpnPresentation("Подключено; внешний трафик проверен", false, "Отключить gfVPN")
    DesktopVpnController.State.STOPPING -> DesktopGfVpnPresentation("Отключение…", null, "Отключение…")
    // DesktopPolicyRuntime reports FAILED while a failed runner or target still needs cleanup.
    // Retrying startTargets with such an owner is rejected. A clean start failure is already STOPPED.
    DesktopVpnController.State.FAILED -> DesktopGfVpnPresentation("Ошибка соединения", false, "Завершить отключение")
}

/** Latency label: measured milliseconds, UDP nodes that a TCP handshake cannot measure, or unreachable. */
internal fun desktopGfVpnLatencyLabel(node: GfVpnNode, latencies: Map<String, Long?>): String? {
    if (node.key !in latencies) return null
    val latency = latencies[node.key]
    return when {
        latency == null -> "недоступен"
        node.protocol.runtime != GfVpnRuntimeKind.XRAY && latency == GfVpnTcpLatencyProbe.UDP_UNMEASURED -> "UDP"
        else -> "$latency мс"
    }
}

/** User actions of the gfVPN settings screen. */
class DesktopGfVpnActions(
    val onSave: (GfVpnV2Settings) -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onMeasure: () -> Unit = {},
    val onSelect: (String) -> Unit = {},
    val onAutoEnabled: (Boolean) -> Unit = {},
    val onConnect: () -> Unit = {},
    val onDisconnect: () -> Unit = {},
)

private fun lines(text: String): List<String> = text.split('\n').map(String::trim).filter(String::isNotEmpty)

@Composable
fun DesktopGfVpnSettingsScreen(
    settings: GfVpnV2Settings,
    nodes: List<GfVpnNode>,
    latencies: Map<String, Long?>,
    autoEnabled: Boolean,
    message: String?,
    error: String?,
    busy: Boolean,
    state: DesktopVpnController.State,
    operationPending: Boolean,
    actions: DesktopGfVpnActions,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    showTitle: Boolean = true,
    runtimeSupported: Boolean = true,
) {
    var manual by remember(settings.manualLinks) { mutableStateOf(settings.manualLinks) }
    var subscriptions by remember(settings.subscriptionUrls) {
        mutableStateOf(settings.subscriptionUrls.joinToString("\n"))
    }
    var backend by remember(settings.backendSpec) { mutableStateOf(settings.backendSpec) }
    var apiKey by remember(settings.backendApiKey) { mutableStateOf(settings.backendApiKey) }
    val unsaved = manual != settings.manualLinks ||
        lines(subscriptions) != settings.subscriptionUrls ||
        backend != settings.backendSpec ||
        apiKey != settings.backendApiKey
    val editingEnabled = state == DesktopVpnController.State.STOPPED && !operationPending && !busy
    val presentation = desktopGfVpnPresentation(state)
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (showTitle) Text("gfVPN", style = MaterialTheme.typography.titleLarge)
        DesktopGfVpnConnectionCard(
            presentation = presentation,
            state = state,
            connectEnabled = runtimeSupported && nodes.isNotEmpty() && !unsaved && !operationPending && !busy,
            runtimeSupported = runtimeSupported,
            disconnectEnabled = !operationPending,
            autoEnabled = autoEnabled,
            autoToggleEnabled = editingEnabled && (runtimeSupported || autoEnabled),
            onConnect = actions.onConnect,
            onDisconnect = actions.onDisconnect,
            onAutoEnabled = actions.onAutoEnabled,
        )
        DesktopGfVpnServerList(
            selection = settings.selection,
            nodes = nodes,
            latencies = latencies,
            enabled = editingEnabled,
            onSelect = actions.onSelect,
            onMeasure = actions.onMeasure,
        )
        Text("Ссылки и подписки", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = manual,
            onValueChange = { manual = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Ссылки серверов (по одной на строку)") },
            supportingText = {
                Text("vless://, vmess://, trojan://, hy2://, wireguard:// или конфиг WireGuard (WARP)")
            },
            minLines = 4,
            enabled = editingEnabled,
        )
        OutlinedTextField(
            value = subscriptions,
            onValueChange = { subscriptions = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Адреса подписок (по одному на строку)") },
            supportingText = { Text("Формат v2rayNG/Hiddify: список ссылок, обычный или base64.") },
            minLines = 2,
            enabled = editingEnabled,
        )
        OutlinedTextField(
            value = backend,
            onValueChange = { backend = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Источник get_config: url;front;pubkey (необязательно)") },
            singleLine = true,
            enabled = editingEnabled,
        )
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Ключ доступа к get_config (необязательно)") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            enabled = editingEnabled,
        )
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (unsaved) Text("Сохраните изменения перед подключением.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    actions.onSave(
                        settings.withEditedSources(
                            manualLinks = manual.trim(),
                            subscriptionUrls = lines(subscriptions),
                            backendSpec = backend.trim(),
                            backendApiKey = apiKey.trim(),
                        ),
                    )
                },
                enabled = editingEnabled && unsaved,
            ) { Text("Сохранить") }
            OutlinedButton(
                onClick = actions.onRefresh,
                enabled = editingEnabled &&
                    !unsaved &&
                    (settings.subscriptionUrls.isNotEmpty() || settings.backendSpec.isNotBlank()),
                colors = desktopSurfaceOutlinedButtonColors(),
            ) { Text("Обновить подписки") }
        }
    }
}

@Composable
private fun DesktopGfVpnConnectionCard(
    presentation: DesktopGfVpnPresentation,
    state: DesktopVpnController.State,
    connectEnabled: Boolean,
    disconnectEnabled: Boolean,
    autoEnabled: Boolean,
    autoToggleEnabled: Boolean,
    runtimeSupported: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Подключение", style = MaterialTheme.typography.titleSmall)
            Text(
                "gfVPN v2 запускает Xray-core (VLESS, Reality, VMess, Trojan), hysteria2 или WireGuard (WARP) " +
                    "для выбранного сервера и пропускает трафик через маршрутизацию Ozero.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(desktopString("gfvpn_trust_warning"), style = MaterialTheme.typography.bodySmall)
            Text(
                presentation.status,
                color = if (state == DesktopVpnController.State.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
            if (!runtimeSupported) {
                Text(desktopString("desktop_gfvpn_unavailable"), style = MaterialTheme.typography.bodySmall)
            }
            when (presentation.connectAction) {
                true -> Button(onClick = onConnect, enabled = connectEnabled) { Text(presentation.label) }
                false -> OutlinedButton(
                    onClick = onDisconnect,
                    enabled = disconnectEnabled,
                    colors = desktopSurfaceOutlinedButtonColors(),
                ) { Text(presentation.label) }
                null -> OutlinedButton(onClick = {}, enabled = false) { Text(presentation.label) }
            }
            SettingsToggle("Использовать в Auto-режиме", autoEnabled, autoToggleEnabled, onAutoEnabled)
        }
    }
}

@Composable
private fun DesktopGfVpnServerList(
    selection: String,
    nodes: List<GfVpnNode>,
    latencies: Map<String, Long?>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onMeasure: () -> Unit,
) {
    Text("Серверы", style = MaterialTheme.typography.titleMedium)
    if (nodes.isEmpty()) {
        Text("Добавьте ссылку на сервер или подписку.", style = MaterialTheme.typography.bodyMedium)
        return
    }
    val countries = nodes.mapNotNull(GfVpnNode::country).distinct().sorted()
    val options = listOf(GfVpnNodeSelector.AUTO to "Авто — самый быстрый доступный") +
        countries.map { "country:$it" to "Страна: $it" } +
        nodes.map { node ->
            val latency = desktopGfVpnLatencyLabel(node, latencies)?.let { " · $it" }.orEmpty()
            node.key to node.label + " · " + node.protocol.scheme + latency
        }
    options.forEach { (key, label) ->
        SettingsOptionCard(
            label = label,
            selected = selection == key,
            enabled = enabled,
            onClick = { onSelect(key) },
            modifier = Modifier.testTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + key),
        )
    }
    OutlinedButton(onClick = onMeasure, enabled = enabled, colors = desktopSurfaceOutlinedButtonColors()) {
        Text("Проверить задержку")
    }
}
