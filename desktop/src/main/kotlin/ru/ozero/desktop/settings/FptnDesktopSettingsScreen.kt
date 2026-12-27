package ru.ozero.desktop.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.app.ui.settings.engines.FptnExperimental
import ru.ozero.app.ui.settings.engines.FptnCategories
import ru.ozero.app.ui.settings.engines.FptnOption
import ru.ozero.app.ui.settings.engines.FptnSniEditor
import ru.ozero.app.ui.settings.engines.FptnSniContentState
import ru.ozero.app.ui.settings.engines.FptnSharedScreen
import ru.ozero.app.ui.settings.engines.FptnScreenState
import ru.ozero.app.ui.settings.engines.FptnScreenActions
import ru.ozero.app.ui.settings.engines.FptnServerChoice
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

data class FptnAdvancedSettings(
    val bypassMethod: FptnBypassMethod = FptnBypassMethod.DEFAULT,
    val onBypassMethodChange: (FptnBypassMethod) -> Unit = {},
    val preferences: DesktopUserPreferences = DesktopUserPreferences(),
    val onExperimentalSave: (Boolean, Boolean, Int, Int, Boolean) -> Unit = { _, _, _, _, _ -> },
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
    onBack: (() -> Unit)? = null,
    advanced: FptnAdvancedSettings = FptnAdvancedSettings(),
) {
    val bypassMethod = advanced.bypassMethod
    val onBypassMethodChange = advanced.onBypassMethodChange
    val preferences = advanced.preferences
    val onExperimentalSave = advanced.onExperimentalSave
    val sharedPolicy = tokenActions.sharedPolicy
    val canSelectServer = !sharedPolicy && canSelectFptnServer(state, operationPending)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedMessage = desktopString("desktop_fptn_token_saved")
    var tokenDraft by remember(servers, savedToken) { mutableStateOf(savedToken) }
    var tokenEditing by remember(servers, savedToken) { mutableStateOf(servers.isEmpty()) }
    val duplicateNames = remember(servers) { servers.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    val autoLabel = desktopString("fptn_server_auto")
    FptnSharedScreen(
        modifier = modifier, title = desktopString("fptn_settings_title"), onBack = onBack, snackbar = snackbar,
        scrollState = scrollState,
        serverPickerKey = canSelectServer,
        state = FptnScreenState(
            token = tokenDraft, tokenError = tokenActions.importError,
            tokenLabels = FptnTokenLabels(
                title = desktopString("fptn_section_token"),
                description = desktopString("fptn_section_token_description"),
                hint = desktopString("fptn_token_hint"), save = desktopString("fptn_token_save"),
                edit = desktopString("fptn_token_edit"), botHint = desktopString("fptn_bot_hint"),
            ),
            tokenEditing = tokenEditing, tokenSaving = !canSelectServer,
            bypassTitle = desktopString("fptn_section_bypass"),
            bypassSummary = if (bypassMethod.usesSni) {
                "${bypassMethod.displayName} · ${sniEditorState.saved}"
            } else {
                bypassMethod.displayName
            },
            bypassEnabled = true,
            serverTitle = desktopString("fptn_section_servers"),
            serverSummary = when {
                servers.isEmpty() -> desktopString("fptn_no_token")
                tokenActions.autoSelect -> autoLabel
                else -> selectedServer?.name ?: autoLabel
            },
            hasToken = servers.isNotEmpty(), serverEnabled = canSelectServer,
            autoLabel = autoLabel, autoSelected = tokenActions.autoSelect,
            servers = servers.map { server ->
                FptnServerChoice(
                    server, server.name, fptnCountryFlag(server.countryCode),
                    !tokenActions.autoSelect && server == selectedServer,
                    "fptn_server_${FptnDesktopServerSelection.serverId(server)}",
                    detail = "${server.host}:${server.port}".takeIf { server.name in duplicateNames },
                    onSelect = { onSelectServer(server) },
                )
            },
        ),
        actions = FptnScreenActions(
            onTokenChange = {
                tokenDraft = it
                tokenActions.clearError()
            },
            onTokenEdit = {
                if (canSelectServer) {
                    tokenDraft = savedToken
                    tokenEditing = true
                }
            },
            onTokenSave = {
                if (tokenActions.save(tokenDraft.trim())) {
                    tokenDraft = tokenDraft.trim()
                    if (servers.isNotEmpty()) tokenEditing = false
                    scope.launch { snackbar.showSnackbar(savedMessage) }
                }
            },
            onAutoSelect = tokenActions.selectAuto,
        ),
        categories = fptnCategories(bypassMethod, onBypassMethodChange),
        sni = if (bypassMethod.usesSni) {
            FptnSniEditor(
                state = FptnSniContentState(
                    draft = sniEditorState.draft,
                    title = desktopString("fptn_section_sni"),
                    description = desktopString("fptn_sni_description"),
                    hint = desktopString("fptn_sni_hint"),
                    reset = desktopString("fptn_sni_reset"),
                    save = desktopString("fptn_sni_save"),
                    enabled = canSelectServer,
                    resetEnabled = sniEditorState.saved != DEFAULT_FPTN_SNI_DOMAIN ||
                        sniEditorState.draft != DEFAULT_FPTN_SNI_DOMAIN,
                    saveEnabled = sniEditorState.draft != sniEditorState.saved,
                    supportingText = sniEditorState.error
                        ?: desktopString("desktop_fptn_saved_value", sniEditorState.saved),
                    error = sniEditorState.error != null,
                ),
                change = sniEditorActions.onChange, reset = sniEditorActions.onReset, save = sniEditorActions.onSave,
            )
        } else {
            null
        },
        closeLabel = desktopString("fptn_close"),
        experimental = FptnExperimental(
            button = desktopString("fptn_experimental_button"), title = desktopString("fptn_experimental_title"),
            reconnectHeader = desktopString("fptn_experimental_reconnect_header"),
            networkLabel = desktopString("fptn_reconnect_network"), ipLabel = desktopString("fptn_reconnect_ip"),
            attemptsHeader = desktopString("fptn_experimental_attempts_header"),
            attemptsLabel = { desktopString("fptn_max_attempts", it) },
            pauseLabel = { desktopString("fptn_pause_seconds", it) },
            othersHeader = desktopString("fptn_experimental_others_header"),
            resetLabel = desktopString("fptn_reset_server"), saveLabel = desktopString("fptn_experimental_save"),
            cancelLabel = desktopString("fptn_experimental_cancel"),
            network = preferences.fptnReconnectOnNetworkChange, ip = preferences.fptnReconnectOnIpChange,
            attempts = preferences.fptnMaxReconnectAttempts, pause = preferences.fptnReconnectPauseSeconds,
            reset = preferences.fptnResetServerOnDisconnect, save = onExperimentalSave,
        ),
        statusMessages = listOfNotNull(
            tokenActions.connectionError?.takeUnless { it == failure || it == SHARED_POLICY_ENGINE_MESSAGE },
            failure?.takeUnless { it == SHARED_POLICY_ENGINE_MESSAGE },
        ),
    )
}

@Composable
private fun fptnCategories(
    bypassMethod: FptnBypassMethod,
    onBypassMethodChange: (FptnBypassMethod) -> Unit,
): FptnCategories = FptnCategories(
    options = listOf(
        FptnOption(
            desktopString("fptn_bypass_sni_label"), bypassMethod == FptnBypassMethod.SNI,
            "fptn_bypass_sni",
        ) { onBypassMethodChange(FptnBypassMethod.SNI) },
        FptnOption(
            desktopString("fptn_bypass_obfuscation_label"), bypassMethod == FptnBypassMethod.OBFUSCATION,
            "fptn_bypass_obfuscation",
        ) { onBypassMethodChange(FptnBypassMethod.OBFUSCATION) },
        FptnOption(
            desktopString("fptn_bypass_reality_label"), bypassMethod.isReality,
            "fptn_bypass_reality",
        ) {
            if (!bypassMethod.isReality) onBypassMethodChange(FptnBypassMethod.DEFAULT_REALITY)
        },
    ),
    variantTitle = if (bypassMethod.isReality) desktopString("fptn_bypass_reality_variant") else null,
    variants = if (bypassMethod.isReality) {
        FptnBypassMethod.REALITY_METHODS.map { method ->
            FptnOption(
                method.displayName, bypassMethod == method,
                "fptn_bypass_reality_${method.name.lowercase()}",
            ) { onBypassMethodChange(method) }
        }
    } else {
        emptyList()
    },
    warning = if (bypassMethod.isReality) desktopString("fptn_bypass_reality_warning") else null,
)
