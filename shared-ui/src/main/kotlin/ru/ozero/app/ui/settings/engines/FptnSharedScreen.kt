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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
    categories: FptnCategories,
    sni: FptnSniEditor?,
    closeLabel: String,
    experimental: FptnExperimental,
    statusMessages: List<String> = emptyList(),
    serverPickerKey: Any? = null,
) {
    var bypassOpen by remember { mutableStateOf(false) }
    var serversOpen by remember(serverPickerKey) { mutableStateOf(false) }
    var experimentalOpen by remember { mutableStateOf(false) }
    val bypassScrollState = rememberScrollState()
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
            state = state, actions = actions,
            onBypass = { bypassOpen = true },
            onServers = { serversOpen = true },
            experimentalButton = experimental.button,
            onExperimental = { experimentalOpen = true },
            statusMessages = statusMessages,
        )
        if (bypassOpen) {
            ModalBottomSheet(onDismissRequest = { bypassOpen = false }, sheetState = bypassSheetState) {
                Column(
                    Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp).verticalScroll(bypassScrollState),
                ) {
                    FptnCategoryContent(categories)
                    sni?.let { FptnSniContent(it.state, it.change, it.reset, it.save) }
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = { bypassOpen = false },
                        modifier = Modifier.fillMaxWidth().testTag("fptn_close"),
                    ) {
                        Text(closeLabel)
                    }
                }
            }
        }
        if (experimentalOpen) {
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
