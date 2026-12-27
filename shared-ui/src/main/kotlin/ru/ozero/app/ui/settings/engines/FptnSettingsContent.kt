package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun FptnSettingsContent(
    state: FptnScreenState,
    actions: FptnScreenActions,
    scrollState: ScrollState,
    onBypass: () -> Unit,
    onServers: () -> Unit,
    experimentalButton: String,
    onExperimental: () -> Unit,
    statusMessages: List<String>,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(scrollState).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FptnTokenCard(
            tokenDraft = state.token, error = state.tokenError, labels = state.tokenLabels,
            tokenEditing = state.tokenEditing, tokenSaving = state.tokenSaving,
            onDraftChange = actions.onTokenChange, onEdit = actions.onTokenEdit,
            onSave = actions.onTokenSave, maskDraft = true,
        )
        FptnBypassCard(state.bypassTitle, state.bypassSummary, onBypass)
        FptnServersCard(
            state.hasToken, state.serverTitle, state.serverSummary,
            onServers.takeIf { state.serverEnabled },
        )
        OutlinedButton(
            onClick = onExperimental,
            modifier = Modifier.fillMaxWidth().testTag("fptn_experimental_button"),
        ) {
            Text(experimentalButton)
        }
        Spacer(modifier = Modifier.height(16.dp))
        statusMessages.forEach { FptnStatusCard(it) }
    }
}

@Composable
private fun FptnBypassCard(title: String, summary: String, onOpen: () -> Unit) {
    FptnCard(testTag = "fptn_bypass_card", onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            FptnCardHeader(icon = Icons.Filled.Lock, title = title, modifier = Modifier.weight(1f))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
