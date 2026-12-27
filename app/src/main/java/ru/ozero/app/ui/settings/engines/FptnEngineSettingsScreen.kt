package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
    var experimentalVisible by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val tokenSavedMessage = stringResource(R.string.fptn_token_saved)
    val tokenSaveErrorMessage = stringResource(R.string.fptn_token_save_error)

    LaunchedEffect(state.savedToken, state.tokenInvalid) {
        tokenDraft = state.savedToken
        tokenEditing = state.savedToken.isBlank() || state.tokenInvalid
        tokenDraftInvalid = state.tokenInvalid
    }

    Scaffold(
        modifier = Modifier.testTag("fptn_settings"),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = { FptnSettingsTopBar(onBack) },
    ) { padding ->
        var sniDraft by remember(state.sniDomain) { mutableStateOf(state.sniDomain) }
        val invalid = if (tokenEditing) tokenDraftInvalid else state.tokenInvalid
        FptnSharedScreen(
            modifier = Modifier.padding(padding),
            scrollState = rememberScrollState(),
            state = FptnScreenState(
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
                bypassEnabled = true,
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
            ),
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
            bypassControls = { close ->
                FptnBypassCategorySection(state.bypassMethod, viewModel::onBypassMethodChange)
                if (state.bypassMethod.usesSni) {
                    FptnBypassSniSection(
                        sniDraft,
                        { sniDraft = it },
                        {
                            sniDraft = FptnConfig.DEFAULT_SNI_DOMAIN
                            viewModel.onSniDomainChange(sniDraft)
                        },
                        { sniDraft.trim().takeIf { it.isNotBlank() }?.let(viewModel::onSniDomainChange) },
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = close, modifier = Modifier.fillMaxWidth().testTag("fptn_close")) {
                    Text(stringResource(R.string.fptn_close))
                }
            },
            footer = {
                ExperimentalSettingsButton { experimentalVisible = true }
                Spacer(modifier = Modifier.height(16.dp))
            },
        )
    }

    if (experimentalVisible) {
        FptnExperimentalDialog(
            state = state,
            onSave = { network, ip, maxAttempts, pauseSeconds, resetServer ->
                viewModel.onReconnectNetworkChange(network)
                viewModel.onReconnectIpChange(ip)
                viewModel.onMaxAttemptsChange(maxAttempts)
                viewModel.onPauseSecondsChange(pauseSeconds)
                viewModel.onResetServerChange(resetServer)
            },
            onDismiss = { experimentalVisible = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FptnSettingsTopBar(onBack: () -> Unit) {
    TopAppBar(
        title = { Text(stringResource(R.string.fptn_settings_title)) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
        },
    )
}

@Composable
private fun ExperimentalSettingsButton(onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag("fptn_experimental_button"),
    ) {
        Text(stringResource(R.string.fptn_experimental_button))
    }
}

@Composable
private fun FptnBypassCategorySection(
    selected: FptnBypassMethod,
    onSelect: (FptnBypassMethod) -> Unit,
) {
    val isReality = selected.isReality
    FptnBypassCategoryRow(
        label = stringResource(R.string.fptn_bypass_sni_label),
        selected = selected == FptnBypassMethod.SNI,
        onClick = { onSelect(FptnBypassMethod.SNI) },
        tag = "fptn_bypass_sni",
    )
    FptnBypassCategoryRow(
        label = stringResource(R.string.fptn_bypass_obfuscation_label),
        selected = selected == FptnBypassMethod.OBFUSCATION,
        onClick = { onSelect(FptnBypassMethod.OBFUSCATION) },
        tag = "fptn_bypass_obfuscation",
    )
    FptnBypassCategoryRow(
        label = stringResource(R.string.fptn_bypass_reality_label),
        selected = isReality,
        onClick = { if (!isReality) onSelect(FptnBypassMethod.DEFAULT_REALITY) },
        tag = "fptn_bypass_reality",
    )
    if (isReality) {
        Text(
            text = stringResource(R.string.fptn_bypass_reality_variant),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 40.dp, top = 8.dp),
        )
        FptnBypassMethod.REALITY_METHODS.forEach { method ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(selected = selected == method, onClick = { onSelect(method) })
                    .padding(start = 32.dp, end = 16.dp, top = 2.dp, bottom = 2.dp)
                    .testTag("fptn_bypass_reality_${method.name.lowercase()}"),
            ) {
                RadioButton(selected = selected == method, onClick = { onSelect(method) })
                Text(
                    text = method.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        Text(
            text = stringResource(R.string.fptn_bypass_reality_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(start = 40.dp, top = 4.dp, bottom = 4.dp),
        )
    }
}

@Composable
private fun FptnBypassCategoryRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(end = 16.dp, top = 4.dp, bottom = 4.dp)
            .testTag(tag),
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun FptnBypassSniSection(
    sniDraft: String,
    onSniDraftChange: (String) -> Unit,
    onReset: () -> Unit,
    onSave: () -> Unit,
) {
    Spacer(modifier = Modifier.height(12.dp))
    Text(
        text = stringResource(R.string.fptn_section_sni),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = stringResource(R.string.fptn_sni_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
    OutlinedTextField(
        value = sniDraft,
        onValueChange = onSniDraftChange,
        label = { Text(stringResource(R.string.fptn_sni_hint)) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .testTag("fptn_sni_field"),
        singleLine = true,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(
            onClick = onReset,
            modifier = Modifier.weight(1f).testTag("fptn_sni_reset"),
        ) {
            Text(stringResource(R.string.fptn_sni_reset))
        }
        TextButton(
            onClick = onSave,
            modifier = Modifier.testTag("fptn_sni_save"),
        ) {
            Text(stringResource(R.string.fptn_sni_save))
        }
    }
}

@Composable
private fun FptnExperimentalDialog(
    state: FptnSettingsUiState,
    onSave: (
        reconnectNetwork: Boolean,
        reconnectIp: Boolean,
        maxAttempts: Int,
        pauseSeconds: Int,
        resetServer: Boolean,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    var reconnectNetwork by remember { mutableStateOf(state.reconnectOnNetworkChange) }
    var reconnectIp by remember { mutableStateOf(state.reconnectOnIpChange) }
    var maxAttempts by remember { mutableStateOf(state.maxReconnectAttempts) }
    var pauseSeconds by remember { mutableStateOf(state.reconnectPauseSeconds) }
    var resetServer by remember { mutableStateOf(state.resetServerOnDisconnect) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fptn_experimental_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.fptn_experimental_reconnect_header),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FptnSwitchRow(
                    label = stringResource(R.string.fptn_reconnect_network),
                    checked = reconnectNetwork,
                    onCheckedChange = { reconnectNetwork = it },
                    tag = "fptn_exp_reconnect_network",
                )
                FptnSwitchRow(
                    label = stringResource(R.string.fptn_reconnect_ip),
                    checked = reconnectIp,
                    onCheckedChange = { reconnectIp = it },
                    tag = "fptn_exp_reconnect_ip",
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.fptn_experimental_attempts_header),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.fptn_max_attempts, maxAttempts),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = maxAttempts.toFloat(),
                    onValueChange = { maxAttempts = it.toInt() },
                    valueRange = 1f..10f,
                    steps = 8,
                    modifier = Modifier.testTag("fptn_exp_max_attempts"),
                )
                Text(
                    text = stringResource(R.string.fptn_pause_seconds, pauseSeconds),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = pauseSeconds.toFloat(),
                    onValueChange = { pauseSeconds = it.toInt() },
                    valueRange = 1f..10f,
                    steps = 8,
                    modifier = Modifier.testTag("fptn_exp_pause_seconds"),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.fptn_experimental_others_header),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FptnSwitchRow(
                    label = stringResource(R.string.fptn_reset_server),
                    checked = resetServer,
                    onCheckedChange = { resetServer = it },
                    tag = "fptn_exp_reset_server",
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(reconnectNetwork, reconnectIp, maxAttempts, pauseSeconds, resetServer)
                    onDismiss()
                },
                modifier = Modifier.testTag("fptn_exp_save"),
            ) {
                Text(stringResource(R.string.fptn_experimental_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("fptn_exp_cancel")) {
                Text(stringResource(R.string.fptn_experimental_cancel))
            }
        },
    )
}

@Composable
private fun FptnSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
