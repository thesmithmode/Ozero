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
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
    bypassControls: @Composable (onClose: () -> Unit) -> Unit,
    footer: @Composable () -> Unit = {},
) {
    var bypassOpen by remember { mutableStateOf(false) }
    var serversOpen by remember { mutableStateOf(false) }
    val bypassSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val serverSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    FptnSettingsContent(
        scrollState = scrollState,
        modifier = modifier,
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
        footer = footer,
    )
    if (bypassOpen && state.bypassEnabled) {
        ModalBottomSheet(onDismissRequest = { bypassOpen = false }, sheetState = bypassSheetState) {
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState())) {
                bypassControls { bypassOpen = false }
            }
        }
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
