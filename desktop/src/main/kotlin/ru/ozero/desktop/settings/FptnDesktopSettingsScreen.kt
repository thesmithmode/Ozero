package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun canSelectFptnServer(
    state: DesktopVpnController.State,
    operationPending: Boolean,
): Boolean = state == DesktopVpnController.State.STOPPED && !operationPending

@Composable
fun FptnDesktopSettingsScreen(
    modifier: Modifier = Modifier,
    servers: List<FptnDesktopServer>,
    selectedServer: FptnDesktopServer?,
    sniEditorState: FptnSniEditorUiState,
    sniEditorActions: FptnSniEditorUiActions,
    state: DesktopVpnController.State,
    operationPending: Boolean,
    failure: String?,
    importError: String?,
    onImport: () -> Unit,
    onSelectServer: (FptnDesktopServer) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    scrollState: ScrollState = rememberScrollState(),
) {
    val active = state in setOf(
        DesktopVpnController.State.ACTIVE_UNVERIFIED,
        DesktopVpnController.State.VERIFIED,
    )
    val connected = state == DesktopVpnController.State.VERIFIED
    val canSelectServer = canSelectFptnServer(state, operationPending)
    val canConnect = servers.isNotEmpty() &&
        selectedServer != null &&
        state == DesktopVpnController.State.STOPPED &&
        !operationPending
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(scrollState).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("FPTN", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Токен хранится локально, чтобы его не приходилось импортировать при каждом запуске.",
            color = OzeroDesktopPalette.Text2,
        )
        Button(onClick = onImport, enabled = state == DesktopVpnController.State.STOPPED && !operationPending) {
            Text(if (servers.isEmpty()) "Импортировать токен" else "Заменить токен")
        }
        importError?.let { StatusCard(it) }
        if (servers.isNotEmpty()) {
            Text("Сервер", style = MaterialTheme.typography.titleMedium)
            servers.forEach { server ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = canSelectServer) {
                        onSelectServer(server)
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = server == selectedServer,
                        onClick = { onSelectServer(server) },
                        enabled = canSelectServer,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(server.name)
                        Text("${server.host}:${server.port}", color = OzeroDesktopPalette.Text2)
                    }
                    server.countryCode?.let { Text(it, color = OzeroDesktopPalette.Aqua) }
                }
            }
            FptnSniEditor(
                state = sniEditorState,
                actions = sniEditorActions,
                enabled = state == DesktopVpnController.State.STOPPED && !operationPending,
            )
        }
        failure?.let { StatusCard(it) }
        Button(
            onClick = if (active || state == DesktopVpnController.State.FAILED) onDisconnect else onConnect,
            modifier = Modifier.fillMaxWidth(),
            enabled = if (active || state == DesktopVpnController.State.FAILED) {
                !operationPending
            } else {
                canConnect
            },
        ) {
            Text(
                when {
                    operationPending -> "Подождите…"
                    state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Проверка подключения…"
                    connected || state == DesktopVpnController.State.FAILED -> "Отключить FPTN"
                    else -> "Подключить FPTN"
                },
            )
        }
        StatusCard(
            "FPTN запускается через нативный host runtime и системный TUN. Отключите его перед переключением движка.",
        )
    }
}

@Composable
private fun FptnSniEditor(
    state: FptnSniEditorUiState,
    actions: FptnSniEditorUiActions,
    enabled: Boolean,
) {
    OutlinedTextField(
        value = state.draft,
        onValueChange = actions.onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("SNI-домен") },
        supportingText = { Text(state.error ?: "Сохранённое значение: ${state.saved}") },
        isError = state.error != null,
        singleLine = true,
        enabled = enabled,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = actions.onSave,
            enabled = enabled && state.draft != state.saved,
        ) { Text("Сохранить SNI") }
        OutlinedButton(
            onClick = actions.onReset,
            enabled = enabled && state.saved != DEFAULT_FPTN_SNI_DOMAIN,
        ) { Text("По умолчанию") }
    }
}

@Composable
private fun StatusCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}
