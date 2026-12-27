package ru.ozero.app.ui.strategy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

data class StrategyDomainListLabels(
    val title: String, val reset: String, val add: String, val count: @Composable (Int) -> String,
    val delete: String, val addTitle: String, val name: String, val sites: String,
    val invalid: String, val save: String, val cancel: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedStrategyDomainListsSheet(
    onDismiss: () -> Unit,
    labels: StrategyDomainListLabels,
    lists: List<DomainList>,
    onToggle: (String) -> Unit,
    onAdd: ((String, List<String>) -> Unit)?,
    onDelete: ((String) -> Unit)?,
    onReset: (() -> Unit)?,
    enabled: Boolean,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("domain_lists_sheet").semantics {
            dismiss {
                onDismiss()
                true
            }
        },
    ) {
        var showAddDialog by rememberSaveable { mutableStateOf(false) }

        if (showAddDialog && onAdd != null) {
            AddDomainListDialog(
                labels = labels,
                onConfirm = { name, sites ->
                    onAdd(name, sites)
                    showAddDialog = false
                },
                onDismiss = { showAddDialog = false },
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = labels.title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Row {
                    if (onReset != null) {
                        TextButton(onClick = onReset, enabled = enabled) {
                            Text(labels.reset)
                        }
                    }
                    if (onAdd != null) {
                        FloatingActionButton(
                            onClick = { if (enabled) showAddDialog = true },
                            modifier = Modifier.testTag("domain_list_add_fab"),
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = labels.add)
                        }
                    }
                }
            }
            lists.forEach { list ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("domain_list_card_${list.id}"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            modifier = Modifier.testTag("domain_list_toggle_${list.id}"),
                            checked = list.isActive,
                            onCheckedChange = { if (enabled) onToggle(list.id) },
                            enabled = enabled,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = list.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = labels.count(list.domains.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (list.domains.isNotEmpty()) {
                                Text(
                                    text = list.domains.take(3).joinToString(", "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (!list.isBuiltIn && onDelete != null) {
                            TextButton(
                                onClick = { onDelete(list.id) },
                                enabled = enabled,
                                modifier = Modifier.testTag("domain_list_delete_${list.id}"),
                            ) {
                                Text(labels.delete)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddDomainListDialog(
    labels: StrategyDomainListLabels,
    onConfirm: (name: String, sites: List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var sitesText by rememberSaveable { mutableStateOf("") }
    var invalidDomain by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(labels.addTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(labels.name) },
                    modifier = Modifier.fillMaxWidth().testTag("add_list_name"),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = sitesText,
                    onValueChange = {
                        sitesText = it
                        invalidDomain = false
                    },
                    label = { Text(labels.sites) },
                    modifier = Modifier.fillMaxWidth().testTag("add_list_sites"),
                    isError = invalidDomain,
                    supportingText = if (invalidDomain) {
                        { Text(labels.invalid) }
                    } else {
                        null
                    },
                    minLines = 3,
                    maxLines = 8,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val sites = parseDomainListDraft(sitesText)
                    when {
                        name.isBlank() || sites.isEmpty() -> Unit
                        sites.any { !isValidDomainListEntry(it) } -> invalidDomain = true
                        else -> onConfirm(name.trim(), sites)
                    }
                },
                modifier = Modifier.testTag("add_list_confirm"),
            ) {
                Text(labels.save)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(labels.cancel)
            }
        },
    )
}
