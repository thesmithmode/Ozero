package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class FptnScreenState(
    val token: String,
    val tokenError: String?,
    val tokenLabels: FptnTokenLabels,
    val tokenEditing: Boolean,
    val tokenSaving: Boolean,
    val bypassTitle: String,
    val bypassSummary: String,
    val bypassEnabled: Boolean,
    val serverTitle: String,
    val serverSummary: String,
    val hasToken: Boolean,
    val serverEnabled: Boolean,
    val autoLabel: String,
    val autoSelected: Boolean,
    val servers: List<FptnServerChoice>,
)

internal data class FptnScreenActions(
    val onTokenChange: (String) -> Unit,
    val onTokenEdit: () -> Unit,
    val onTokenSave: () -> Unit,
    val onAutoSelect: (() -> Unit)?,
)

/** Android-derived page structure; adapters supply platform-specific bypass controls and feedback. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FptnSharedScreen(
    state: FptnScreenState,
    actions: FptnScreenActions,
    scrollState: ScrollState,
    modifier: Modifier = Modifier,
    title: String,
    onBack: (() -> Unit)?,
    snackbar: SnackbarHostState,
    categories: FptnCategories?,
    sni: FptnSniEditor?,
    closeLabel: String,
    experimental: FptnExperimental? = null,
    statusMessages: List<String> = emptyList(),
    serverPickerKey: Any? = null,
) {
    var bypassOpen by remember { mutableStateOf(false) }
    var serversOpen by remember(serverPickerKey) { mutableStateOf(false) }
    var experimentalOpen by remember { mutableStateOf(false) }
    val bypassSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val serverSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    Scaffold(
        modifier = modifier,
        topBar = { onBack?.let { FptnHeader(title, it) } },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        FptnSettingsContent(
            scrollState = scrollState,
            modifier = Modifier.padding(padding),
            token = {
                FptnTokenCard(
                    tokenDraft = state.token, error = state.tokenError, labels = state.tokenLabels,
                    tokenEditing = state.tokenEditing, tokenSaving = state.tokenSaving,
                    onDraftChange = actions.onTokenChange, onEdit = actions.onTokenEdit,
                    onSave = actions.onTokenSave, maskDraft = true,
                )
            },
            bypass = {
                FptnCard("fptn_bypass_card", onClick = if (state.bypassEnabled) ({ bypassOpen = true }) else null) {
                    androidx.compose.foundation.layout.Row(modifier = Modifier.fillMaxWidth()) {
                        FptnCardHeader(Icons.Filled.Lock, state.bypassTitle, Modifier.weight(1f))
                        if (state.bypassEnabled) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                        }
                    }
                    Text(
                        state.bypassSummary, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
                    )
                }
            },
            servers = {
                FptnServersCard(
                    state.hasToken, state.serverTitle, state.serverSummary,
                    if (state.serverEnabled && state.hasToken) ({ serversOpen = true }) else null,
                )
            },
            footer = {
                experimental?.let { model ->
                    OutlinedButton(
                        onClick = { experimentalOpen = true },
                        modifier = Modifier.fillMaxWidth().testTag("fptn_experimental_button"),
                    ) { Text(model.button) }
                    Spacer(Modifier.height(16.dp))
                }
                statusMessages.forEach { FptnStatusCard(it) }
            },
        )
        if (bypassOpen && state.bypassEnabled) {
            ModalBottomSheet(onDismissRequest = { bypassOpen = false }, sheetState = bypassSheetState) {
                Column(
                    Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState()),
                ) {
                    categories?.let { FptnCategoryContent(it) }
                    sni?.let { FptnSniContent(it.state, it.change, it.reset, it.save) }
                    if (categories != null) Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = { bypassOpen = false },
                        modifier = Modifier.fillMaxWidth().testTag("fptn_close"),
                    ) {
                        Text(closeLabel)
                    }
                }
            }
        }
        if (experimentalOpen && experimental != null) {
            FptnExperimentalDialog(experimental) { experimentalOpen = false }
        }
        if (serversOpen && state.serverEnabled && state.hasToken) {
            ModalBottomSheet(onDismissRequest = { serversOpen = false }, sheetState = serverSheetState) {
                FptnServerChoices(
                    autoLabel = state.autoLabel, autoSelected = state.autoSelected,
                    onAutoSelect = actions.onAutoSelect?.let { action ->
                        {
                            action()
                            serversOpen = false
                        }
                    },
                    servers = state.servers.map { server ->
                        server.copy(
                            onSelect = {
                                server.onSelect()
                                serversOpen = false
                            },
                        )
                    },
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FptnHeader(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack, modifier = Modifier.testTag("fptn_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
        },
    )
}
