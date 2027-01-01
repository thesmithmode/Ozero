package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.enginewarp.WarpEditDraft

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WarpEditScreen(
    title: String,
    backLabel: String,
    saveLabel: String,
    doHLabel: String?,
    presentation: WarpEditorPresentation,
    saveEnabled: Boolean = true,
    draft: WarpEditDraft,
    errorMessage: String?,
    onDraftChange: (WarpEditDraft) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onCancel, modifier = Modifier.testTag("warp_edit_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                    }
                },
                actions = {
                    TextButton(onClick = onSave, enabled = saveEnabled) {
                        Text(saveLabel)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (errorMessage != null) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            WarpEditorFields(draft, presentation, onDraftChange)
            if (doHLabel != null) {
                WarpDoHSection(
                    label = doHLabel,
                    selected = draft.doHProvider,
                    onSelect = { onDraftChange(draft.copy(doHProvider = it)) },
                )
            }
        }
    }
}

@Composable
private fun WarpDoHSection(
    label: String,
    selected: ru.ozero.enginewarp.DoHProvider,
    onSelect: (ru.ozero.enginewarp.DoHProvider) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag("warp_doh_section"),
        colors = CardDefaults.cardColors(
            containerColor = OzeroPalette.Bg1,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            ru.ozero.enginewarp.DoHProvider.entries.forEach { provider ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = selected == provider,
                            role = Role.RadioButton,
                            onClick = { onSelect(provider) },
                        )
                        .testTag("warp_doh_${provider.name.lowercase()}")
                        .radioChoiceSemantics(provider.displayName, selected == provider),
                ) {
                    RadioButton(
                        selected = selected == provider,
                        onClick = null,
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    )
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }
}
