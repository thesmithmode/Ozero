package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun canSelectFptnServer(
    state: DesktopVpnController.State,
    operationPending: Boolean,
): Boolean = state == DesktopVpnController.State.STOPPED && !operationPending

/** Desktop-only: FPTN owns the system TUN while connected, so engine switches need a disconnect first. */
internal const val FPTN_DESKTOP_TUN_NOTE =
    "В ПК-версии FPTN работает через системный TUN. Отключите его перед переключением движка."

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
    onSaveToken: (String) -> Boolean = { false },
    onClearImportError: () -> Unit = {},
) {
    val active = state in setOf(
        DesktopVpnController.State.ACTIVE_UNVERIFIED,
        DesktopVpnController.State.VERIFIED,
    )
    val connected = state == DesktopVpnController.State.VERIFIED
    var tokenDraft by remember(servers) { mutableStateOf("") }
    val canSelectServer = canSelectFptnServer(state, operationPending)
    val canConnect = servers.isNotEmpty() &&
        selectedServer != null &&
        state == DesktopVpnController.State.STOPPED &&
        !operationPending
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(scrollState).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("FPTN", style = MaterialTheme.typography.titleLarge)
        FptnCard("fptn_about_card") {
            Text(
                desktopString("fptn_about_description"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                FPTN_DESKTOP_TUN_NOTE,
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FptnCard("fptn_token_card") {
            FptnCardHeader(Icons.Filled.Refresh, "Обновление токена")
            Text(
                "Токен хранится локально, чтобы его не приходилось импортировать при каждом запуске.",
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = tokenDraft,
                onValueChange = {
                    tokenDraft = it
                    onClearImportError()
                },
                modifier = Modifier.fillMaxWidth().testTag("fptn_token_input"),
                label = { Text("Токен FPTN") },
                enabled = canSelectServer,
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                isError = importError != null,
                supportingText = { importError?.let { Text(it) } },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { if (onSaveToken(tokenDraft.trim())) tokenDraft = "" },
                    enabled = canSelectServer && tokenDraft.isNotBlank(),
                    modifier = Modifier.testTag("fptn_token_save"),
                ) { Text("Сохранить") }
                if (tokenDraft.isNotEmpty()) {
                    OutlinedButton(
                        enabled = canSelectServer,
                        onClick = {
                            tokenDraft = ""
                            onClearImportError()
                        },
                    ) { Text("Отмена") }
                }
            }
            Text("Из файла", style = MaterialTheme.typography.labelMedium)
            OutlinedButton(
                onClick = onImport,
                enabled = state == DesktopVpnController.State.STOPPED && !operationPending,
                modifier = Modifier.padding(top = 12.dp),
            ) {
                Text(if (servers.isEmpty()) "Импортировать токен" else "Заменить токен")
            }
        }
        FptnCard("fptn_bypass_card") {
            FptnCardHeader(Icons.Filled.Lock, "SNI")
            FptnSniEditor(
                state = sniEditorState,
                actions = sniEditorActions,
                enabled = state == DesktopVpnController.State.STOPPED && !operationPending,
            )
        }
        if (servers.isNotEmpty()) {
            FptnCard("fptn_server_list") {
                FptnCardHeader(Icons.Filled.LocationOn, "Ваши VPN-серверы")
                servers.forEach { server ->
                    FptnServerRow(server, server == selectedServer, canSelectServer) { onSelectServer(server) }
                }
            }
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
    }
}

@Composable
private fun FptnServerRow(server: FptnDesktopServer, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        server.countryCode?.let {
            Text(it, modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyLarge)
        }
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
            Text(server.name, style = MaterialTheme.typography.bodyMedium)
            Text(
                "${server.host}:${server.port}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FptnSniEditor(
    state: FptnSniEditorUiState,
    actions: FptnSniEditorUiActions,
    enabled: Boolean,
) {
    OutlinedTextField(
        value = state.draft,
        onValueChange = actions.onChange,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        label = { Text("SNI-домен") },
        supportingText = { Text(state.error ?: "Сохранённое значение: ${state.saved}") },
        isError = state.error != null,
        singleLine = true,
        enabled = enabled,
    )
    FlowRow(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}

@Composable
private fun FptnCard(tag: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
private fun FptnCardHeader(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}
