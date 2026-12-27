package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import ru.ozero.app.ui.settings.engines.FptnSharedScreen
import ru.ozero.app.ui.settings.engines.FptnScreenState
import ru.ozero.app.ui.settings.engines.FptnScreenActions
import ru.ozero.app.ui.settings.engines.FptnCard
import ru.ozero.app.ui.settings.engines.FptnCardHeader
import ru.ozero.app.ui.settings.engines.FptnServerChoice
import ru.ozero.app.ui.settings.engines.FptnServerChoices
import ru.ozero.app.ui.settings.engines.FptnServersCard
import ru.ozero.app.ui.settings.engines.FptnSettingsContent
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
    onSelectServer: (FptnDesktopServer) -> Unit,
    scrollState: ScrollState = rememberScrollState(),
    tokenActions: FptnTokenActions = FptnTokenActions(),
    savedToken: String = "",
) {
    val sharedPolicy = tokenActions.sharedPolicy
    val canSelectServer = !sharedPolicy && canSelectFptnServer(state, operationPending)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedMessage = desktopString("desktop_fptn_token_saved")
    var tokenDraft by remember(servers, savedToken) { mutableStateOf(savedToken) }
    var tokenEditing by remember(servers, savedToken) { mutableStateOf(servers.isEmpty()) }
    val duplicateNames = remember(servers) { servers.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    val autoLabel = desktopString("fptn_server_auto")
    Box(modifier) {
        FptnSharedScreen(
            scrollState = scrollState,
            state = FptnScreenState(
                token = tokenDraft, tokenError = tokenActions.importError,
                tokenLabels = FptnTokenLabels(
                    title = when {
                        tokenActions.importError != null -> desktopString("fptn_section_token")
                        servers.isEmpty() -> desktopString("desktop_fptn_token_missing")
                        else -> desktopString("desktop_fptn_token_saved")
                    },
                    description = desktopString("fptn_section_token_description"),
                    hint = desktopString("fptn_token_hint"), save = desktopString("fptn_token_save"),
                    edit = desktopString("fptn_token_edit"), botHint = desktopString("fptn_bot_hint"),
                ),
                tokenEditing = tokenEditing, tokenSaving = !canSelectServer,
                bypassTitle = desktopString("fptn_section_bypass"),
                bypassSummary = "SNI · ${sniEditorState.saved}", bypassEnabled = true,
                serverTitle = desktopString("fptn_section_servers"),
                serverSummary = if (servers.isEmpty()) desktopString("fptn_no_token") else
                    if (tokenActions.autoSelect) autoLabel else selectedServer?.name ?: autoLabel,
                hasToken = servers.isNotEmpty(), serverEnabled = canSelectServer,
                autoLabel = autoLabel, autoSelected = tokenActions.autoSelect,
                servers = servers.map { server ->
                    FptnServerChoice(server, server.name, fptnCountryFlag(server.countryCode),
                        !tokenActions.autoSelect && server == selectedServer,
                        "fptn_server_${FptnDesktopServerSelection.serverId(server)}",
                        detail = "${server.host}:${server.port}".takeIf { server.name in duplicateNames },
                        onSelect = { onSelectServer(server) })
                },
            ),
            actions = FptnScreenActions(
                onTokenChange = { tokenDraft = it; tokenActions.clearError() },
                onTokenEdit = { if (canSelectServer) { tokenDraft = savedToken; tokenEditing = true } },
                onTokenSave = {
                    if (tokenActions.save(tokenDraft.trim())) {
                        tokenDraft = tokenDraft.trim()
                        if (servers.isNotEmpty()) tokenEditing = false
                        scope.launch { snackbar.showSnackbar(savedMessage) }
                    }
                },
                onAutoSelect = tokenActions.selectAuto,
            ),
            bypassControls = { close ->
                FptnSniEditor(sniEditorState, sniEditorActions, canSelectServer)
                TextButton(onClick = close, modifier = Modifier.fillMaxWidth().testTag("fptn_close")) {
                    Text(desktopString("fptn_close"))
                }
            },
            footer = {
                tokenActions.connectionError?.takeUnless { it == failure || it == SHARED_POLICY_ENGINE_MESSAGE }
                    ?.let { StatusCard(it) }
                failure?.takeUnless { it == SHARED_POLICY_ENGINE_MESSAGE }?.let { StatusCard(it) }
            },
        )
        SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter))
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
