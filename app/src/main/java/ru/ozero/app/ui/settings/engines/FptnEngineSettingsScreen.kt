package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ru.ozero.app.R
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.FptnToken

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FptnEngineSettingsScreen(
    onBack: () -> Unit,
    viewModel: FptnEngineSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var tokenDraft by remember { mutableStateOf("") }
    var tokenEditing by rememberSaveable { mutableStateOf(true) }
    var tokenDraftInvalid by rememberSaveable { mutableStateOf(false) }
    var tokenSaving by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val tokenSavedMessage = stringResource(R.string.fptn_token_saved)
    val tokenSaveErrorMessage = stringResource(R.string.fptn_token_save_error)

    LaunchedEffect(state.savedToken, state.tokenInvalid) {
        tokenDraft = state.savedToken
        tokenEditing = state.savedToken.isBlank() || state.tokenInvalid
        tokenDraftInvalid = state.tokenInvalid
    }

    var sniDraft by remember(state.sniDomain) { mutableStateOf(state.sniDomain) }
    val invalid = if (tokenEditing) tokenDraftInvalid else state.tokenInvalid
    FptnSharedScreen(
        modifier = Modifier.testTag("fptn_settings"),
        title = stringResource(R.string.fptn_settings_title), onBack = onBack, snackbar = snackbarHostState,
        scrollState = rememberScrollState(),
        state = fptnScreenState(state, viewModel, tokenDraft, tokenEditing, tokenSaving, invalid),
        actions = FptnScreenActions(
            onTokenChange = {
                tokenDraft = it
                tokenDraftInvalid = false
            },
            onTokenEdit = {
                tokenEditing = true
                tokenDraftInvalid = state.tokenInvalid
            },
            onTokenSave = {
                val token = tokenDraft.trim()
                if (FptnToken.parse(token) == null) {
                    tokenDraftInvalid = true
                } else {
                    coroutineScope.launch {
                        tokenSaving = true
                        try {
                            viewModel.onTokenSave(token)
                            tokenDraft = token
                            tokenEditing = false
                            tokenDraftInvalid = false
                            snackbarHostState.showSnackbar(tokenSavedMessage)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            snackbarHostState.showSnackbar(tokenSaveErrorMessage)
                        } finally {
                            tokenSaving = false
                        }
                    }
                }
            },
            onAutoSelect = { viewModel.onAutoSelect() },
        ),
        categories = fptnCategories(state, viewModel),
        sni = fptnSniEditorFor(state, viewModel, { sniDraft }, { sniDraft = it }),
        closeLabel = stringResource(R.string.fptn_close),
        experimental = fptnExperimental(state, viewModel),
    )
}

@Composable
private fun fptnSniEditorFor(
    state: FptnSettingsUiState,
    viewModel: FptnEngineSettingsViewModel,
    draft: () -> String,
    change: (String) -> Unit,
): FptnSniEditor? {
    if (!state.bypassMethod.usesSni) return null
    return fptnSniEditor(
        draft = draft(),
        change = change,
        reset = {
            change(FptnConfig.DEFAULT_SNI_DOMAIN)
            viewModel.onSniDomainChange(draft())
        },
        save = { draft().trim().takeIf { it.isNotBlank() }?.let(viewModel::onSniDomainChange) },
    )
}

@Composable
private fun fptnSniEditor(
    draft: String,
    change: (String) -> Unit,
    reset: () -> Unit,
    save: () -> Unit,
): FptnSniEditor = FptnSniEditor(
    FptnSniContentState(
        draft = draft, title = stringResource(R.string.fptn_section_sni),
        description = stringResource(R.string.fptn_sni_description),
        hint = stringResource(R.string.fptn_sni_hint),
        reset = stringResource(R.string.fptn_sni_reset), save = stringResource(R.string.fptn_sni_save),
    ),
    change = change,
    reset = reset,
    save = save,
)

@Composable
private fun fptnScreenState(
    state: FptnSettingsUiState,
    viewModel: FptnEngineSettingsViewModel,
    tokenDraft: String,
    tokenEditing: Boolean,
    tokenSaving: Boolean,
    invalid: Boolean,
): FptnScreenState = FptnScreenState(
    token = tokenDraft,
    tokenError = if (invalid) stringResource(R.string.fptn_token_invalid) else null,
    tokenLabels = FptnTokenLabels(
        title = stringResource(R.string.fptn_section_token),
        description = stringResource(R.string.fptn_section_token_description),
        hint = stringResource(R.string.fptn_token_hint),
        save = stringResource(R.string.fptn_token_save),
        edit = stringResource(R.string.fptn_token_edit),
        botHint = stringResource(R.string.fptn_bot_hint),
    ),
    tokenEditing = tokenEditing, tokenSaving = tokenSaving,
    bypassTitle = stringResource(R.string.fptn_section_bypass),
    bypassSummary = if (state.bypassMethod.usesSni) {
        "${state.bypassMethod.displayName} · ${state.sniDomain}"
    } else {
        state.bypassMethod.displayName
    },
    serverTitle = stringResource(R.string.fptn_section_servers),
    serverSummary = when {
        !state.hasToken -> stringResource(R.string.fptn_no_token)
        state.autoSelect -> stringResource(R.string.fptn_server_auto)
        else -> state.selectedServerName ?: stringResource(R.string.fptn_server_auto)
    },
    hasToken = state.hasToken, serverEnabled = state.hasToken,
    autoLabel = stringResource(R.string.fptn_server_auto), autoSelected = state.autoSelect,
    servers = state.servers.map { server ->
        FptnServerChoice(
            server, server.name, fptnCountryFlag(server.countryCode),
            !state.autoSelect && state.selectedServerName == server.name,
            "fptn_server_${server.name}", onSelect = { viewModel.onServerSelect(server.name) },
        )
    },
)

@Composable
private fun fptnCategories(
    state: FptnSettingsUiState,
    viewModel: FptnEngineSettingsViewModel,
): FptnCategories = FptnCategories(
    options = listOf(
        FptnOption(
            stringResource(R.string.fptn_bypass_sni_label), state.bypassMethod == FptnBypassMethod.SNI,
            "fptn_bypass_sni",
        ) { viewModel.onBypassMethodChange(FptnBypassMethod.SNI) },
        FptnOption(
            stringResource(R.string.fptn_bypass_obfuscation_label),
            state.bypassMethod == FptnBypassMethod.OBFUSCATION,
            "fptn_bypass_obfuscation",
        ) { viewModel.onBypassMethodChange(FptnBypassMethod.OBFUSCATION) },
        FptnOption(
            stringResource(R.string.fptn_bypass_reality_label), state.bypassMethod.isReality,
            "fptn_bypass_reality",
        ) {
            if (!state.bypassMethod.isReality) {
                viewModel.onBypassMethodChange(FptnBypassMethod.DEFAULT_REALITY)
            }
        },
    ),
    variantTitle = if (state.bypassMethod.isReality) stringResource(R.string.fptn_bypass_reality_variant) else null,
    variants = if (state.bypassMethod.isReality) {
        FptnBypassMethod.REALITY_METHODS.map { method ->
            FptnOption(
                method.displayName, state.bypassMethod == method,
                "fptn_bypass_reality_${method.name.lowercase()}",
            ) { viewModel.onBypassMethodChange(method) }
        }
    } else {
        emptyList()
    },
    warning = if (state.bypassMethod.isReality) stringResource(R.string.fptn_bypass_reality_warning) else null,
)

@Composable
private fun fptnExperimental(
    state: FptnSettingsUiState,
    viewModel: FptnEngineSettingsViewModel,
): FptnExperimental = FptnExperimental(
    button = stringResource(R.string.fptn_experimental_button),
    title = stringResource(R.string.fptn_experimental_title),
    reconnectHeader = stringResource(R.string.fptn_experimental_reconnect_header),
    networkLabel = stringResource(R.string.fptn_reconnect_network),
    ipLabel = stringResource(R.string.fptn_reconnect_ip),
    attemptsHeader = stringResource(R.string.fptn_experimental_attempts_header),
    attemptsLabel = { stringResource(R.string.fptn_max_attempts, it) },
    pauseLabel = { stringResource(R.string.fptn_pause_seconds, it) },
    othersHeader = stringResource(R.string.fptn_experimental_others_header),
    resetLabel = stringResource(R.string.fptn_reset_server),
    saveLabel = stringResource(R.string.fptn_experimental_save),
    cancelLabel = stringResource(R.string.fptn_experimental_cancel),
    network = state.reconnectOnNetworkChange, ip = state.reconnectOnIpChange,
    attempts = state.maxReconnectAttempts, pause = state.reconnectPauseSeconds, reset = state.resetServerOnDisconnect,
    save = { network, ip, attempts, pause, reset ->
        viewModel.onReconnectNetworkChange(network)
        viewModel.onReconnectIpChange(ip)
        viewModel.onMaxAttemptsChange(attempts)
        viewModel.onPauseSecondsChange(pause)
        viewModel.onResetServerChange(reset)
    },
)
