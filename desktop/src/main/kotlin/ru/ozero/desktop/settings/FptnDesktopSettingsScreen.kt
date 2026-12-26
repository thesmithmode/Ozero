package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.FptnAboutCard
import ru.ozero.app.ui.settings.engines.FptnCard
import ru.ozero.app.ui.settings.engines.FptnCardHeader
import ru.ozero.app.ui.settings.engines.FptnServerChoice
import ru.ozero.app.ui.settings.engines.FptnServerChoices
import ru.ozero.app.ui.settings.engines.FptnServersCard
import ru.ozero.app.ui.settings.engines.FptnTokenCard
import ru.ozero.app.ui.settings.engines.FptnTokenLabels
import ru.ozero.app.ui.settings.engines.fptnCountryFlag
import ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun canSelectFptnServer(
    state: DesktopVpnController.State,
    operationPending: Boolean,
): Boolean = state == DesktopVpnController.State.STOPPED && !operationPending

/** Desktop-only: FPTN owns the system TUN while connected, so engine switches need a disconnect first. */
internal const val FPTN_DESKTOP_TUN_NOTE =
    "В ПК-версии FPTN работает через системный TUN. Отключите его перед переключением движка."

class FptnTokenActions(
    val importError: String? = null,
    val save: (String) -> Boolean = { false },
    val clearError: () -> Unit = {},
    val connectionError: String? = null,
    val sharedPolicy: Boolean = false,
    val autoSelect: Boolean = false,
    val selectAuto: (() -> Unit)? = null,
)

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
    onImport: () -> Unit,
    onSelectServer: (FptnDesktopServer) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    scrollState: ScrollState = rememberScrollState(),
    tokenActions: FptnTokenActions = FptnTokenActions(),
) {
    val sharedPolicy = tokenActions.sharedPolicy
    val active = state in setOf(
        DesktopVpnController.State.ACTIVE_UNVERIFIED,
        DesktopVpnController.State.VERIFIED,
    )
    val connected = state == DesktopVpnController.State.VERIFIED
    val canSelectServer = !sharedPolicy && canSelectFptnServer(state, operationPending)
    val canConnect = servers.isNotEmpty() &&
        selectedServer != null &&
        state == DesktopVpnController.State.STOPPED &&
        !operationPending
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(scrollState).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FptnAboutCard(desktopString("fptn_about_description"))
        OutlinedButton(onClick = onImport, enabled = canSelectServer) {
            Text(if (servers.isEmpty()) "Импортировать токен" else "Заменить токен")
        }
        DesktopFptnTokenCard(servers, canSelectServer, tokenActions)
        FptnCard("fptn_bypass_card") {
            FptnCardHeader(Icons.Filled.Lock, "SNI")
            FptnSniEditor(
                state = sniEditorState,
                actions = sniEditorActions,
                enabled = canSelectServer,
            )
        }
        if (servers.isNotEmpty()) {
            DesktopFptnServersCard(servers, selectedServer, canSelectServer, tokenActions, onSelectServer)
        } else if (tokenActions.importError == null) {
            FptnServersCard(
                hasToken = false,
                title = desktopString("fptn_section_servers"),
                currentLabel = desktopString("fptn_no_token"),
                onOpen = null,
            )
        }
        tokenActions.connectionError?.takeUnless { it == failure }?.let { StatusCard(it) }
        failure?.let { StatusCard(it) }
        if (sharedPolicy) {
            StatusCard(SHARED_POLICY_ENGINE_MESSAGE)
        } else {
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
        Text(FPTN_DESKTOP_TUN_NOTE, style = MaterialTheme.typography.bodySmall)
        Text(
            "Токен хранится локально, чтобы его не приходилось импортировать при каждом запуске.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun DesktopFptnServersCard(
    servers: List<FptnDesktopServer>,
    selectedServer: FptnDesktopServer?,
    enabled: Boolean,
    actions: FptnTokenActions,
    onSelect: (FptnDesktopServer) -> Unit,
) {
    var open by remember(enabled, servers) { mutableStateOf(false) }
    val autoLabel = desktopString("fptn_server_auto")
    val selectedLabel = if (actions.autoSelect) autoLabel else selectedServer?.name ?: autoLabel
    val duplicateNames = remember(servers) { servers.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    FptnServersCard(
        hasToken = true,
        title = desktopString("fptn_section_servers"),
        currentLabel = selectedLabel,
        onOpen = if (enabled) ({ open = true }) else null,
    )
    if (open && enabled) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(desktopString("fptn_section_servers")) },
            text = {
                FptnServerChoices(
                    autoLabel = autoLabel,
                    autoSelected = actions.autoSelect,
                    onAutoSelect = actions.selectAuto?.let { selectAuto ->
                        {
                            open = false
                            selectAuto()
                        }
                    },
                    servers = servers.map { server ->
                        FptnServerChoice(
                            key = server,
                            label = server.name,
                            flag = fptnCountryFlag(server.countryCode),
                            selected = !actions.autoSelect && server == selectedServer,
                            tag = "fptn_server_${FptnDesktopServerSelection.serverId(server)}",
                            detail = "${server.host}:${server.port}".takeIf { server.name in duplicateNames },
                            onSelect = {
                                open = false
                                onSelect(server)
                            },
                        )
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text(desktopString("backup_cancel")) }
            },
        )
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
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("fptn_sni_field"),
        label = { Text(desktopString("fptn_section_sni")) },
        supportingText = { Text(state.error ?: desktopString("desktop_fptn_saved_value", state.saved)) },
        isError = state.error != null,
        singleLine = true,
        enabled = enabled,
    )
    FlowRow(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = actions.onSave,
            enabled = enabled && state.draft != state.saved,
            modifier = Modifier.testTag("fptn_sni_save"),
        ) { Text(desktopString("fptn_sni_save")) }
        OutlinedButton(
            onClick = actions.onReset,
            enabled = enabled && (state.saved != DEFAULT_FPTN_SNI_DOMAIN || state.draft != DEFAULT_FPTN_SNI_DOMAIN),
            modifier = Modifier.testTag("fptn_sni_reset"),
        ) { Text(desktopString("fptn_sni_reset")) }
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
private fun DesktopFptnTokenCard(
    servers: List<FptnDesktopServer>,
    canSelectServer: Boolean,
    tokenActions: FptnTokenActions,
) {
    var tokenDraft by remember(servers) { mutableStateOf("") }
    var tokenEditing by remember(servers) { mutableStateOf(servers.isEmpty()) }
    FptnTokenCard(
        tokenDraft = tokenDraft,
        error = tokenActions.importError,
        labels = FptnTokenLabels(
            title = when {
                tokenActions.importError != null -> desktopString("fptn_section_token")
                servers.isEmpty() -> desktopString("desktop_fptn_token_missing")
                else -> desktopString("desktop_fptn_token_saved")
            },
            description = desktopString("fptn_section_token_description"),
            hint = desktopString("fptn_token_hint"),
            save = desktopString("fptn_token_save"),
            edit = desktopString("fptn_token_edit"),
            botHint = desktopString("fptn_bot_hint"),
        ),
        tokenEditing = tokenEditing,
        tokenSaving = !canSelectServer,
        maskDraft = true,
        onDraftChange = {
            tokenDraft = it
            tokenActions.clearError()
        },
        onEdit = {
            if (canSelectServer) {
                tokenDraft = ""
                tokenEditing = true
            }
        },
        onSave = {
            if (tokenActions.save(tokenDraft.trim())) {
                tokenDraft = ""
                if (servers.isNotEmpty()) tokenEditing = false
            }
        },
    )
}
