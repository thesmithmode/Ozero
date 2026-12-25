package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiProbeDomainList
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.engines.byedpi.desktopByeDpiStrategyRank
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.DesktopSavedByeDpiStrategy
import ru.ozero.desktop.settings.desktopString
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

@Composable
internal fun DesktopByeDpiStrategyScreen(
    modifier: Modifier,
    state: DesktopByeDpiStrategyState,
    canStart: Boolean,
    canApply: Boolean,
    onBack: () -> Unit,
    onStart: (String) -> Unit,
    onStop: () -> Unit,
    onApply: (DesktopByeDpiStrategyResult) -> Unit,
    onShowPrevious: () -> Unit = {},
    saved: DesktopSavedByeDpiPanel = DesktopSavedByeDpiPanel(),
    loadGroups: () -> List<DesktopByeDpiProbeDomainList> = DesktopByeDpiStrategyCatalog::domainLists,
) {
    val availableGroups = remember(loadGroups) { runCatching(loadGroups).getOrNull() }
    var selectedGroups by remember { mutableStateOf(DesktopByeDpiStrategyCatalog.defaultGroups) }
    var groupsPicked by remember { mutableStateOf(false) }
    LaunchedEffect(state.groupId, groupsPicked, availableGroups) {
        historicalSelection(state.groupId, groupsPicked, availableGroups)?.let { selectedGroups = it }
    }
    val groupId = availableGroups?.let { DesktopByeDpiStrategyCatalog.selectionId(selectedGroups, it) }.orEmpty()
    val group = availableGroups?.let { DesktopByeDpiStrategyCatalog.selectedGroup(groupId, it) }
    val busy = state.running || state.cleanupPending
    val editable = canApply && !busy
    val libraryUi = remember { SavedStrategyUiState() }
    val ranked = remember(state.results) { state.results.sortedWith(desktopByeDpiStrategyRank) }
    LazyColumn(
        modifier = modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("heading") {
            TextButton(onClick = onBack) { Text(desktopString("settings_back")) }
            Text(desktopString("strategy_test_title"), style = MaterialTheme.typography.titleLarge)
            Text(
                desktopString("desktop_bye_strategy_note"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item("controls") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StrategyDomainSelector(selectedGroups, !busy && availableGroups != null) { updated ->
                    selectedGroups = updated
                    groupsPicked = true
                }
                StrategyDomainSummary(group, availableGroups != null, selectedGroups.isEmpty())
                if (busy) {
                    OutlinedButton(
                        onClick = onStop, modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-stop"),
                    ) {
                        Text(desktopString("strategy_test_stop"))
                    }
                } else {
                    Button(
                        onClick = { onStart(groupId) }, enabled = canStart && group != null,
                        modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-start"),
                    ) { Text(desktopString("strategy_test_start")) }
                }
                if (!busy && !canStart) InfoCard(desktopString("strategy_test_vpn_running_error"))
                if (state.total > 0) {
                    Text("${state.groupName.orEmpty()} · ${state.results.size} / ${state.total}")
                }
                StrategyHistoryNote(state)
                val currentIncomplete = state.groupId != null && state.completedAtMillis == null
                val saveFailed = state.historyWarning == DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED
                if (!busy && (currentIncomplete || saveFailed)) {
                    TextButton(
                        onClick = {
                            groupsPicked = false
                            onShowPrevious()
                        },
                        modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-previous"),
                    ) {
                        Text(desktopString("desktop_bye_strategy_previous"))
                    }
                }
                if (state.cleanupPending) {
                    Text(
                        desktopString("desktop_bye_strategy_cleanup"),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                state.error?.let { InfoCard(it) }
            }
        }
        strategyResults(saved, libraryUi, ranked, editable, onApply)
    }
    libraryUi.editor?.let { current ->
        SavedStrategyEditor(current, editable, onDismiss = { libraryUi.editor = null }) { name, args ->
            saved.edit(current.id, name, args).also { success ->
                if (success) {
                    libraryUi.failureKey = null
                    libraryUi.editor = null
                }
            }
        }
    }
}

private fun historicalSelection(
    groupId: String?,
    groupsPicked: Boolean,
    availableGroups: List<DesktopByeDpiProbeDomainList>?,
): Set<String>? {
    if (groupsPicked || groupId == null || availableGroups == null) return null
    return DesktopByeDpiStrategyCatalog.selectedGroup(groupId, availableGroups)?.id?.split("+")?.toSet()
}

@Composable
private fun StrategyDomainSummary(
    group: DesktopByeDpiProbeDomainList?,
    assetsAvailable: Boolean,
    emptySelection: Boolean,
) {
    if (group != null) {
        Text(desktopString("domain_list_sites_count", group.domains.size))
    } else {
        Text(
            when {
                !assetsAvailable -> desktopString("desktop_bye_strategy_assets_missing")
                emptySelection -> desktopString("strategy_test_no_sites")
                else -> desktopString("desktop_bye_strategy_site_limit", DesktopByeDpiStrategyScan.MAX_HOSTS)
            },
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun StrategyDomainSelector(selected: Set<String>, enabled: Boolean, onChange: (Set<String>) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val title = DesktopByeDpiStrategyCatalog.choices.firstOrNull { selected == setOf(it.first) }?.second
        ?: "${desktopString("domain_lists_title")} (${selected.size})"
    OutlinedButton(
        onClick = { expanded = true },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-group"),
    ) { Text(title) }
    DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
        DesktopByeDpiStrategyCatalog.choices.forEach { (id, name) ->
            DropdownMenuItem(
                text = { Text(name) },
                leadingIcon = { Checkbox(checked = id in selected, onCheckedChange = null) },
                onClick = { onChange(if (id in selected) selected - id else selected + id) },
                modifier = Modifier.testTag("desktop-byedpi-strategy-group-$id"),
            )
        }
        DropdownMenuItem(
            text = { Text(desktopString("strategy_test_error_close")) },
            onClick = { expanded = false },
            modifier = Modifier.testTag("desktop-byedpi-strategy-groups-done"),
        )
    }
}

private class SavedStrategyUiState {
    var showSaved by mutableStateOf(false)
    var editor by mutableStateOf<SavedStrategyEdit?>(null)
    var failureKey by mutableStateOf<String?>(null)

    fun report(key: String, success: Boolean) {
        failureKey = if (success) null else key
    }
}

private fun LazyListScope.strategyResults(
    saved: DesktopSavedByeDpiPanel,
    ui: SavedStrategyUiState,
    ranked: List<DesktopByeDpiStrategyResult>,
    editable: Boolean,
    onApply: (DesktopByeDpiStrategyResult) -> Unit,
) {
    item("saved-strategies") {
        OutlinedButton(
            onClick = { ui.showSaved = !ui.showSaved },
            modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-saved"),
        ) { Text("${desktopString("saved_strategies_title")} (${saved.entries.size})") }
    }
    if (ui.showSaved) {
        item("saved-add") {
            Button(
                onClick = { ui.editor = SavedStrategyEdit(null, "", "") },
                enabled = editable,
                modifier = Modifier.testTag("desktop-byedpi-saved-add"),
            ) { Text(desktopString("saved_strategy_add_button")) }
            if (saved.entries.isEmpty()) Text(desktopString("saved_strategies_empty"))
        }
        items(
            saved.entries.sortedWith(
                compareByDescending<DesktopSavedByeDpiStrategy> { it.pinned }.thenByDescending { it.addedAtMillis },
            ),
            key = { "saved-${it.id}" },
        ) { entry ->
            SavedStrategyRow(
                entry, editable,
                isActive = entry.args == saved.activeArgs,
                failed = ui.failureKey == entry.id,
                onApply = { ui.report(entry.id, saved.apply(entry.id)) },
                onPin = { ui.report(entry.id, saved.pin(entry.id, !entry.pinned)) },
                onDelete = { ui.report(entry.id, saved.delete(entry.id)) },
                onEdit = { ui.editor = SavedStrategyEdit(entry.id, entry.name, entry.args) },
            )
        }
    } else {
        items(ranked, key = { it.candidate.original }) { result ->
            StrategyResultCard(
                result, editable, onApply,
                alreadySaved = saved.entries.any { it.args == result.candidate.arguments },
                saveFailed = ui.failureKey == result.candidate.original,
                onSave = { args ->
                    ui.report(result.candidate.original, saved.edit(null, "", args))
                },
            )
        }
    }
}

private data class SavedStrategyEdit(val id: String?, val name: String, val args: String)

@Composable
private fun SavedStrategyEditor(
    entry: SavedStrategyEdit,
    editable: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Boolean,
) {
    var name by remember(entry) { mutableStateOf(entry.name) }
    var args by remember(entry) { mutableStateOf(entry.args) }
    var failed by remember(entry) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(desktopString(if (entry.id == null) "saved_strategy_add_title" else "saved_strategy_edit_title"))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { if (it.length <= 80) name = it },
                    label = { Text(desktopString("saved_strategy_rename_hint")) },
                    singleLine = true, modifier = Modifier.testTag("desktop-byedpi-saved-name"),
                )
                OutlinedTextField(
                    value = args, onValueChange = { if (it.length <= 16_384) args = it },
                    label = { Text(desktopString("saved_strategy_command_hint")) },
                    modifier = Modifier.testTag("desktop-byedpi-saved-args"),
                )
                if (failed) InfoCard(desktopString("desktop_bye_strategy_library_failed"))
            }
        },
        confirmButton = {
            TextButton(
                onClick = { failed = !onConfirm(name, args) },
                enabled = editable && args.isNotBlank(),
                modifier = Modifier.testTag("desktop-byedpi-saved-confirm"),
            ) { Text(desktopString("saved_strategy_save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(desktopString("saved_strategy_cancel")) } },
    )
}

@Composable
private fun SavedStrategyRow(
    entry: DesktopSavedByeDpiStrategy,
    editable: Boolean,
    isActive: Boolean,
    failed: Boolean,
    onApply: () -> Unit,
    onPin: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            entry.name.ifBlank { entry.args },
            style = MaterialTheme.typography.titleSmall,
        )
        if (entry.name.isNotBlank()) Text(entry.args, style = MaterialTheme.typography.bodySmall)
        if (entry.pinned) {
            Text(desktopString("desktop_bye_strategy_pinned"), style = MaterialTheme.typography.labelSmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onApply, enabled = editable && !isActive, modifier = Modifier.weight(1f)) {
                Text(desktopString(if (isActive) "desktop_bye_strategy_active" else "saved_strategy_apply"))
            }
            TextButton(
                onClick = { menu = true }, enabled = editable,
                modifier = Modifier.testTag("desktop-byedpi-saved-menu-${entry.id}"),
            ) {
                Text(desktopString("desktop_bye_strategy_actions"))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(desktopString("saved_strategy_edit_title")) },
                    onClick = {
                        menu = false
                        onEdit()
                    },
                )
                DropdownMenuItem(
                    text = { Text(desktopString(if (entry.pinned) "saved_strategy_unpin" else "saved_strategy_pin")) },
                    onClick = {
                        menu = false
                        onPin()
                    },
                )
                DropdownMenuItem(
                    text = { Text(desktopString("saved_strategy_delete")) },
                    onClick = {
                        menu = false
                        onDelete()
                    },
                )
            }
        }
        if (failed) InfoCard(desktopString("desktop_bye_strategy_library_failed"))
    }
}

@Composable
private fun StrategyHistoryNote(state: DesktopByeDpiStrategyState) {
    state.completedAtMillis?.let {
        val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
            .withLocale(Locale.forLanguageTag(LocalDesktopLanguageTag.current))
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
        Text(
            desktopString("desktop_bye_strategy_history", date),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    state.historyWarning?.let { warning ->
        val key = when (warning) {
            DesktopByeDpiStrategyState.HistoryWarning.READ_FAILED -> "desktop_bye_strategy_history_read_failed"
            DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED -> "desktop_bye_strategy_history_save_failed"
            DesktopByeDpiStrategyState.HistoryWarning.NO_SAVED_SCAN -> "desktop_bye_strategy_history_empty"
        }
        InfoCard(desktopString(key))
    }
}

@Composable
private fun StrategyResultCard(
    result: DesktopByeDpiStrategyResult,
    canApply: Boolean,
    onApply: (DesktopByeDpiStrategyResult) -> Unit,
    alreadySaved: Boolean,
    saveFailed: Boolean,
    onSave: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(result.candidate.arguments ?: result.candidate.original, style = MaterialTheme.typography.bodySmall)
        val summary = when {
            result.candidate.arguments == null -> desktopString("desktop_bye_strategy_unsupported")
            result.startFailed -> desktopString("desktop_bye_strategy_start_failed")
            else -> desktopString("desktop_bye_strategy_score", result.successfulSites, result.sites.size)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(summary, modifier = Modifier.weight(1f))
            result.meanLatencyMillis?.let { Text("$it ms") }
        }
        if (result.sites.isNotEmpty()) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(desktopString(if (expanded) "desktop_bye_strategy_hide" else "desktop_bye_strategy_details"))
            }
            if (expanded) {
                result.sites.forEach { site ->
                    Text(
                        "${site.host}: ${site.status?.let { "HTTP $it" } ?: site.failure?.name ?: "—"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (result.successfulSites > 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { onApply(result) }, enabled = canApply, modifier = Modifier.weight(1f)) {
                    Text(desktopString("strategy_test_apply"))
                }
                result.candidate.arguments?.let { args ->
                    TextButton(onClick = { onSave(args) }, enabled = canApply && !alreadySaved) {
                        Text(desktopString(if (alreadySaved) "desktop_bye_strategy_saved" else "saved_strategy_save"))
                    }
                }
            }
            if (saveFailed) InfoCard(desktopString("desktop_bye_strategy_library_failed"))
        }
    }
}
