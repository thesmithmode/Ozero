package ru.ozero.app.ui.strategy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.LocalOzeroMonospace

data class StrategySavedLabels(
    val savedTitle: String, val addButton: String, val empty: String,
    val historyTitle: String, val historyEmpty: String,
    val commandEmpty: String, val addTitle: String, val editTitle: String,
    val renameHint: String, val commandHint: String,
    val save: String, val cancel: String, val pin: String, val unpin: String, val apply: String, val delete: String,
    val unverified: String, val stale: @Composable (String) -> String, val fresh: @Composable (String) -> String,
    val bestOnNetwork: String, val bestOtherNetwork: String, val justNow: String,
    val minutesAgo: @Composable (Long) -> String, val hoursAgo: @Composable (Long) -> String,
    val daysAgo: @Composable (Long) -> String,
)

data class StrategyEditorLimits(val name: Int, val command: Int)

enum class SavedStrategyAddResult { SAVED, DUPLICATE, FAILED }

enum class SavedStrategyEditIntent { UNCHANGED, NAME_ONLY, COMMAND_ONLY, FULL }

data class SavedStrategyEdit(val id: String, val name: String, val command: String, val intent: SavedStrategyEditIntent)

private data class EditDialogState(val id: String?, val name: String, val command: String)

private fun EditDialogState.intent(name: String, command: String): SavedStrategyEditIntent = when {
    name == this.name && command == this.command -> SavedStrategyEditIntent.UNCHANGED
    command == this.command -> SavedStrategyEditIntent.NAME_ONLY
    name == this.name -> SavedStrategyEditIntent.COMMAND_ONLY
    else -> SavedStrategyEditIntent.FULL
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedSavedStrategiesSheet(
    onDismiss: () -> Unit,
    labels: StrategySavedLabels,
    strategies: List<SavedStrategy>,
    usageHistory: List<UsageEntry>?,
    currentNetworkId: String?,
    onApply: (String) -> Unit,
    onDelete: (String) -> Unit,
    onPin: (String, Boolean) -> Unit,
    onEdit: (SavedStrategyEdit, (Boolean) -> Unit) -> Unit,
    onAddManual: (String, String, (SavedStrategyAddResult) -> Unit) -> Unit,
    editable: Boolean = true,
    activeCommand: String? = null,
    editorLimits: StrategyEditorLimits? = null,
    actionError: String? = null,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = savedStrategiesSheetModifier(onDismiss),
    ) {
        var editState by remember { mutableStateOf<EditDialogState?>(null) }
        var savedExpanded by rememberSaveable { mutableStateOf(true) }
        var historyExpanded by rememberSaveable { mutableStateOf(true) }

        editState?.let { state ->
            SavedStrategyEditDialog(
                labels = labels,
                state = state,
                editable = editable,
                limits = editorLimits,
                actionError = actionError,
                onDismiss = { editState = null },
                onConfirm = { name, command, receipt ->
                    val complete: (Boolean, Boolean) -> Unit = { saved, duplicate ->
                        if (editState === state) {
                            if (saved) editState = null
                            receipt(saved, duplicate)
                        }
                    }
                    if (state.id == null) {
                        onAddManual(name, command) {
                            complete(it == SavedStrategyAddResult.SAVED, it == SavedStrategyAddResult.DUPLICATE)
                        }
                    } else {
                        val intent = state.intent(name, command)
                        onEdit(SavedStrategyEdit(state.id, name, command, intent)) { complete(it, false) }
                    }
                },
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SavedStrategiesHeader(
                labels, savedExpanded, editable, { savedExpanded = !savedExpanded },
                { editState = EditDialogState(id = null, name = "", command = "") },
            )
            if (editState == null) actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            SavedStrategiesList(
                labels, strategies, currentNetworkId, editable, activeCommand, savedExpanded,
                onApply, onDelete, onPin,
                onEditSaved = { saved ->
                    editState = EditDialogState(id = saved.id, name = saved.name ?: "", command = saved.command)
                },
            )

            if (usageHistory == null) return@Column
            SavedStrategyHistory(labels, usageHistory, historyExpanded, { historyExpanded = !historyExpanded }, onApply)
        }
    }
}

private fun savedStrategiesSheetModifier(onDismiss: () -> Unit): Modifier =
    Modifier.testTag("saved_strategies_sheet").semantics {
        dismiss {
            onDismiss()
            true
        }
    }

@Composable
private fun SavedStrategyEditDialog(
    labels: StrategySavedLabels,
    state: EditDialogState,
    editable: Boolean,
    limits: StrategyEditorLimits?,
    actionError: String?,
    onDismiss: () -> Unit,
    onConfirm: (name: String, command: String, receipt: (Boolean, Boolean) -> Unit) -> Unit,
) {
    var name by remember { mutableStateOf(state.name) }
    var command by remember { mutableStateOf(state.command) }
    var pending by remember { mutableStateOf(false) }
    var commandError by remember { mutableStateOf(false) }
    val commandErrorText: (@Composable () -> Unit)? = if (commandError && command.isBlank()) {
        { Text(labels.commandEmpty) }
    } else {
        null
    }
    AlertDialog(
        onDismissRequest = { if (!pending) onDismiss() },
        title = {
            Text(
                if (state.id == null) labels.addTitle else labels.editTitle,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (!pending && (limits == null || it.length <= limits.name)) name = it },
                    enabled = !pending,
                    label = { Text(labels.renameHint) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("saved_strategy_name"),
                )
                OutlinedTextField(
                    value = command,
                    onValueChange = {
                        if (!pending) {
                            if (limits == null || it.length <= limits.command) command = it
                            commandError = false
                        }
                    },
                    enabled = !pending,
                    label = { Text(labels.commandHint) },
                    isError = commandError,
                    supportingText = commandErrorText,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("saved_strategy_command"),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = editable && !pending && (limits == null || command.isNotBlank()),
                modifier = Modifier.testTag("saved_strategy_confirm"),
                onClick = {
                    if (command.isBlank()) {
                        commandError = true
                    } else {
                        pending = true
                        onConfirm(name, command) { _, duplicate ->
                            pending = false
                            commandError = duplicate
                        }
                    }
                },
            ) { Text(labels.save) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !pending) { Text(labels.cancel) }
        },
    )
}

@Composable
private fun SectionHeader(title: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(
        onClick = onToggle,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(
            text = if (expanded) "▼ $title" else "▶ $title",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SavedStrategyCard(
    labels: StrategySavedLabels,
    saved: SavedStrategy,
    editable: Boolean,
    isActive: Boolean,
    currentNetworkId: String?,
    onApply: () -> Unit,
    onDelete: () -> Unit,
    onPin: () -> Unit,
    onEdit: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .testTag("saved_item_${saved.id}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SavedStrategyCardHeader(labels, saved, editable, onEdit, onPin)
            Text(
                text = saved.command,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = LocalOzeroMonospace.current,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (currentNetworkId != null) {
                StalenessLabel(labels = labels, lastVerifiedAtMs = saved.lastVerifiedAtMs)
                NetworkBadge(labels = labels, bestNetworks = saved.bestNetworks, currentNetworkId = currentNetworkId)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    enabled = editable && !isActive,
                    onClick = onApply,
                    modifier = Modifier.testTag("saved_apply_${saved.id}"),
                ) { Text(labels.apply) }
                TextButton(
                    enabled = editable,
                    onClick = onDelete,
                    modifier = Modifier.testTag("saved_delete_${saved.id}"),
                ) { Text(labels.delete) }
            }
        }
    }
}

@Composable
private fun HistoryEntryRow(labels: StrategySavedLabels, entry: UsageEntry, index: Int, onApply: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .testTag("history_item_$index"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            entry.name?.let {
                Text(text = it, style = MaterialTheme.typography.labelSmall)
            }
            Text(
                text = entry.command,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = LocalOzeroMonospace.current,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatRelativeTime(labels, entry.appliedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        }
        TextButton(
            onClick = onApply,
            modifier = Modifier.testTag("history_apply_$index"),
        ) { Text(labels.apply) }
    }
}

@Composable
private fun StalenessLabel(labels: StrategySavedLabels, lastVerifiedAtMs: Long) {
    if (lastVerifiedAtMs <= 0L) {
        Text(
            text = labels.unverified,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        )
        return
    }
    val ageMs = System.currentTimeMillis() - lastVerifiedAtMs
    val days = ageMs / (24L * 60L * 60L * 1000L)
    val stale = days >= STALE_THRESHOLD_DAYS
    val text = if (stale) {
        labels.stale(formatRelativeTime(labels, lastVerifiedAtMs))
    } else {
        labels.fresh(formatRelativeTime(labels, lastVerifiedAtMs))
    }
    val color = if (stale) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    }
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun NetworkBadge(labels: StrategySavedLabels, bestNetworks: Set<String>, currentNetworkId: String) {
    if (bestNetworks.isEmpty()) return
    val onCurrentNetwork = currentNetworkId.isNotBlank() && bestNetworks.contains(currentNetworkId)
    val text = if (onCurrentNetwork) {
        labels.bestOnNetwork
    } else {
        labels.bestOtherNetwork
    }
    val color = if (onCurrentNetwork) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    }
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = color)
}

private const val STALE_THRESHOLD_DAYS: Long = 7L

@Composable
private fun formatRelativeTime(labels: StrategySavedLabels, epochMs: Long): String {
    val diffMs = System.currentTimeMillis() - epochMs
    val mins = diffMs / 60_000
    val hours = mins / 60
    val days = hours / 24
    return when {
        mins < 1 -> labels.justNow
        mins < 60 -> labels.minutesAgo(mins)
        hours < 24 -> labels.hoursAgo(hours)
        else -> labels.daysAgo(days)
    }
}

@Composable
private fun SavedStrategyHistory(
    labels: StrategySavedLabels, usageHistory: List<UsageEntry>, historyExpanded: Boolean,
    onToggle: () -> Unit, onApply: (String) -> Unit,
) {
    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

    SectionHeader(
        title = labels.historyTitle,
        expanded = historyExpanded,
        onToggle = onToggle,
    )
    if (historyExpanded) {
        if (usageHistory.isEmpty()) {
            Text(
                text = labels.historyEmpty,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
            )
        }
        usageHistory.forEachIndexed { idx, entry ->
            HistoryEntryRow(
                labels = labels,
                entry = entry,
                index = idx,
                onApply = { onApply(entry.command) },
            )
        }
    }
}

@Composable
private fun SavedStrategyCardHeader(
    labels: StrategySavedLabels, saved: SavedStrategy, editable: Boolean,
    onEdit: () -> Unit, onPin: () -> Unit,
) {
    val ownerSuffix = if (saved.name.isNullOrBlank()) "" else ": ${saved.name}"
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = saved.name ?: saved.command.take(30),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(
            enabled = editable,
            onClick = onEdit,
            modifier = Modifier.testTag("saved_edit_${saved.id}"),
        ) {
            Icon(
                Icons.Filled.Edit,
                contentDescription = labels.editTitle + ownerSuffix,
            )
        }
        IconButton(
            enabled = editable,
            onClick = onPin,
            modifier = Modifier.testTag("saved_pin_${saved.id}"),
        ) {
            Icon(
                if (saved.isPinned) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = (if (saved.isPinned) labels.unpin else labels.pin) + ownerSuffix,
                tint = if (saved.isPinned) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                },
            )
        }
    }
}

@Composable
private fun SavedStrategiesList(
    labels: StrategySavedLabels, strategies: List<SavedStrategy>, currentNetworkId: String?,
    editable: Boolean, activeCommand: String?, savedExpanded: Boolean, onApply: (String) -> Unit,
    onDelete: (String) -> Unit, onPin: (String, Boolean) -> Unit, onEditSaved: (SavedStrategy) -> Unit,
) {
    if (savedExpanded) {
        if (strategies.isEmpty()) {
            Text(
                text = labels.empty,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
            )
        }
        val sorted = strategies.sortedWith(
            compareByDescending<SavedStrategy> { it.isPinned }.thenByDescending { it.addedAt },
        )
        sorted.forEach { saved ->
            SavedStrategyCard(
                labels = labels,
                saved = saved,
                currentNetworkId = currentNetworkId,
                editable = editable,
                isActive = saved.command == activeCommand,
                onApply = { onApply(saved.command) },
                onDelete = { onDelete(saved.id) },
                onPin = { onPin(saved.id, !saved.isPinned) },
                onEdit = { onEditSaved(saved) },
            )
        }
    }
}

@Composable
private fun SavedStrategiesHeader(
    labels: StrategySavedLabels, savedExpanded: Boolean, editable: Boolean,
    onToggle: () -> Unit, onAdd: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionHeader(
            title = labels.savedTitle,
            expanded = savedExpanded,
            onToggle = onToggle,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            enabled = editable,
            onClick = onAdd,
            modifier = Modifier.testTag("add_manual_button"),
        ) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Text(labels.addButton)
        }
    }
}
