package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.strategy.DomainList
import ru.ozero.app.ui.strategy.SavedStrategy
import ru.ozero.app.ui.strategy.SavedStrategyAddResult
import ru.ozero.app.ui.strategy.SharedSavedStrategiesSheet
import ru.ozero.app.ui.strategy.SharedStrategyDomainListsSheet
import ru.ozero.app.ui.strategy.SharedStrategyTestScaffold
import ru.ozero.app.ui.strategy.SheetTarget
import ru.ozero.app.ui.strategy.StrategyDomainListLabels
import ru.ozero.app.ui.strategy.StrategyEditorLimits
import ru.ozero.app.ui.strategy.StrategyResult
import ru.ozero.app.ui.strategy.StrategyResultPresentation
import ru.ozero.app.ui.strategy.StrategySavedLabels
import ru.ozero.app.ui.strategy.StrategyScaffoldLabels
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiProbeDomainList
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.engines.byedpi.desktopByeDpiStrategyRank
import ru.ozero.desktop.settings.desktopString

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
    saved: DesktopSavedByeDpiPanel = DesktopSavedByeDpiPanel(),
    loadGroups: () -> List<DesktopByeDpiProbeDomainList> = DesktopByeDpiStrategyCatalog::domainLists,
) {
    val availableGroups = remember(loadGroups) { runCatching(loadGroups).getOrNull() }
    val selection = rememberStrategySelection(state.groupId, availableGroups)
    val group = selection.group(availableGroups)
    val busy = state.running || state.cleanupPending
    val editable = canApply && !busy
    var sheet by remember { mutableStateOf<SheetTarget?>(null) }
    val failure = desktopString("desktop_bye_strategy_library_failed")
    val rows = strategyRows(state.results, editable, failure, saved, onApply)
    val library = remember(saved.entries) { savedStrategies(saved) }

    SharedStrategyTestScaffold(
        modifier = modifier,
        isRunning = busy,
        strategies = rows.results,
        savedStrategies = library,
        evolutionState = null,
        settings = null,
        onModeChange = null,
        labels = strategyLabels(),
        runSummary = strategySummary(state, selection.selected, group, availableGroups != null, canStart),
        runEnabled = busy || (canStart && group != null),
        domainListsEnabled = !busy && availableGroups != null,
        onBack = onBack,
        onShowSheet = { sheet = it },
        onRunToggle = { if (busy) onStop() else group?.let { onStart(it.id) } },
        onApply = rows.apply,
        onToggleSave = rows.toggleSave,
        resultPresentation = rows.presentation,
    )
    if (sheet == SheetTarget.DomainLists && availableGroups != null) {
        SharedStrategyDomainListsSheet(
            onDismiss = { sheet = null },
            labels = domainLabels(),
            lists = selection.lists(availableGroups),
            enabled = !busy,
            onToggle = selection::toggle,
            onAdd = null,
            onDelete = null,
            onReset = selection::reset,
        )
    }
    if (sheet == SheetTarget.Saved) {
        val editor = remember { StrategyEditorState() }
        SharedSavedStrategiesSheet(
            onDismiss = { sheet = null },
            labels = savedLabels(),
            strategies = library,
            usageHistory = null,
            currentNetworkId = null,
            activeCommand = saved.activeArgs,
            editable = editable,
            editorLimits = StrategyEditorLimits(name = 80, command = 16_384),
            onApply = { editor.apply(saved, it) },
            onDelete = { editor.actionFailed = !saved.delete(it) },
            onPin = { id, pin -> editor.actionFailed = !saved.pin(id, pin) },
            onEdit = { id, name, args, receipt ->
                editor.edit(saved, id, name, args, rows.clearError, receipt)
            },
            onAddManual = { name, args, receipt ->
                editor.add(saved, name, args, rows.clearError, receipt)
            },
            actionError = failure.takeIf { editor.actionFailed },
        )
    }
}

private class StrategyEditorState {
    var actionFailed by mutableStateOf(false)

    fun apply(saved: DesktopSavedByeDpiPanel, command: String) {
        saved.entries.singleOrNull { it.args == command }?.let { actionFailed = !saved.apply(it.id) }
    }

    fun edit(
        saved: DesktopSavedByeDpiPanel,
        id: String,
        name: String,
        args: String,
        clearError: () -> Unit,
        receipt: (Boolean) -> Unit,
    ) {
        val success = saved.edit(id, name, args)
        edited(success, clearError)
        receipt(success)
    }

    fun add(
        saved: DesktopSavedByeDpiPanel,
        name: String,
        args: String,
        clearError: () -> Unit,
        receipt: (SavedStrategyAddResult) -> Unit,
    ) {
        val success = saved.edit(null, name, args)
        edited(success, clearError)
        receipt(if (success) SavedStrategyAddResult.SAVED else SavedStrategyAddResult.FAILED)
    }

    fun edited(success: Boolean, clearError: () -> Unit) {
        actionFailed = !success
        if (success) {
            clearError()
        }
    }
}

private class StrategyRows(
    val results: List<StrategyResult>,
    val presentation: Map<String, StrategyResultPresentation>,
    val apply: (String) -> Unit,
    val toggleSave: (String) -> Unit,
    val clearError: () -> Unit,
)

@Composable
private fun strategyRows(
    measured: List<DesktopByeDpiStrategyResult>,
    editable: Boolean,
    failure: String,
    saved: DesktopSavedByeDpiPanel,
    onApply: (DesktopByeDpiStrategyResult) -> Unit,
): StrategyRows {
    var failedCommand by remember { mutableStateOf<String?>(null) }
    val ranked = remember(measured) { measured.sortedWith(desktopByeDpiStrategyRank) }
    val unsupported = desktopString("desktop_bye_strategy_unsupported")
    val startFailed = desktopString("desktop_bye_strategy_start_failed")
    val results = remember(ranked, unsupported, startFailed) { strategyResults(ranked, unsupported, startFailed) }
    val presentation = remember(ranked, editable, failedCommand, failure) {
        strategyPresentation(ranked, editable, failedCommand, failure)
    }
    return StrategyRows(
        results, presentation,
        apply = { command ->
            ranked.singleOrNull { it.candidate.arguments == command && it.successfulSites > 0 }
                ?.takeIf { editable }?.let(onApply)
        },
        toggleSave = { command ->
            val row = presentation[command]
            if (row != null && row.saveEnabled && row.actionsAvailable) {
                failedCommand = if (toggleSavedStrategy(saved, command)) null else command
            }
        },
        clearError = { failedCommand = null },
    )
}

private fun savedStrategies(saved: DesktopSavedByeDpiPanel): List<SavedStrategy> = saved.entries.map {
    SavedStrategy(it.id, it.args, it.name.ifBlank { null }, it.pinned, it.addedAtMillis)
}

private fun toggleSavedStrategy(saved: DesktopSavedByeDpiPanel, command: String): Boolean {
    val existing = saved.entries.firstOrNull { it.args == command }
    return if (existing == null) saved.edit(null, "", command) else saved.delete(existing.id)
}

private fun strategyResults(
    ranked: List<DesktopByeDpiStrategyResult>,
    unsupported: String,
    startFailed: String,
): List<StrategyResult> = ranked.map { result ->
    StrategyResult(
        command = result.candidate.arguments ?: result.candidate.original,
        successCount = result.successfulSites,
        totalRequests = result.sites.size,
        currentProgress = result.sites.size,
        isCompleted = true,
        avgDurationMs = result.meanLatencyMillis ?: 0L,
        lastSite = result.sites.lastOrNull()?.host,
        lastError = when {
            result.candidate.arguments == null -> unsupported
            result.startFailed -> startFailed
            else -> null
        },
    )
}

private fun strategyPresentation(
    ranked: List<DesktopByeDpiStrategyResult>,
    editable: Boolean,
    failedCommand: String?,
    failure: String,
): Map<String, StrategyResultPresentation> = ranked.associate { result ->
    val command = result.candidate.arguments ?: result.candidate.original
    command to StrategyResultPresentation(
        actionsAvailable = result.successfulSites > 0 && result.candidate.arguments != null,
        actionsEnabled = editable,
        saveEnabled = editable,
        saveError = failure.takeIf { failedCommand == command },
    )
}

@Composable
private fun rememberStrategySelection(
    groupId: String?,
    availableGroups: List<DesktopByeDpiProbeDomainList>?,
): StrategyGroupSelection {
    val selection = remember { StrategyGroupSelection() }
    LaunchedEffect(groupId, availableGroups) {
        if (groupId != null && availableGroups != null) selection.restore(groupId, availableGroups)
    }
    return selection
}

private class StrategyGroupSelection {
    var selected by mutableStateOf(DesktopByeDpiStrategyCatalog.defaultGroups)
        private set
    private var picked = false

    fun restore(id: String, groups: List<DesktopByeDpiProbeDomainList>) {
        if (!picked && DesktopByeDpiStrategyCatalog.selectedGroup(id, groups) != null) {
            selected = id.split("+").toSet()
        }
    }

    fun group(groups: List<DesktopByeDpiProbeDomainList>?): DesktopByeDpiProbeDomainList? {
        if (groups == null) return null
        val id = DesktopByeDpiStrategyCatalog.selectionId(selected, groups)
        return DesktopByeDpiStrategyCatalog.selectedGroup(id, groups)
    }

    fun lists(groups: List<DesktopByeDpiProbeDomainList>) = groups.map {
        DomainList(it.id, it.name, it.domains, isActive = it.id in selected, isBuiltIn = true)
    }

    fun toggle(id: String) {
        selected = if (id in selected) selected - id else selected + id
        picked = true
    }

    fun reset() {
        selected = DesktopByeDpiStrategyCatalog.defaultGroups
        picked = true
    }
}

@Composable
private fun strategySummary(
    state: DesktopByeDpiStrategyState,
    selected: Set<String>,
    group: DesktopByeDpiProbeDomainList?,
    assetsAvailable: Boolean,
    canStart: Boolean,
): String {
    val lines = mutableListOf<String>()
    lines += selectionSummary(selected, group, assetsAvailable, state.running)
    if (!state.running && !state.cleanupPending && !canStart) lines += desktopString("strategy_test_vpn_running_error")
    if (state.running && state.total > 0) {
        lines += "${state.groupName.orEmpty()} · ${state.results.size} / ${state.total}"
    }
    state.historyWarning?.let { warning ->
        val key = when (warning) {
            DesktopByeDpiStrategyState.HistoryWarning.READ_FAILED -> "desktop_bye_strategy_history_read_failed"
            DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED -> "desktop_bye_strategy_history_save_failed"
            DesktopByeDpiStrategyState.HistoryWarning.NO_SAVED_SCAN -> "desktop_bye_strategy_history_empty"
        }
        lines += desktopString(key)
    }
    if (state.cleanupPending) lines += desktopString("desktop_bye_strategy_cleanup")
    state.error?.let { lines += it }
    return lines.joinToString("\n")
}

@Composable
private fun selectionSummary(
    selected: Set<String>,
    group: DesktopByeDpiProbeDomainList?,
    assetsAvailable: Boolean,
    running: Boolean,
): List<String> {
    if (!assetsAvailable) return listOf(desktopString("desktop_bye_strategy_assets_missing"))
    val title = if (running) {
        DesktopByeDpiStrategyCatalog.choices.firstOrNull { selected == setOf(it.first) }?.second
            ?: "${desktopString("domain_lists_title")} (${selected.size})"
    } else {
        null
    }
    val detail = when {
        group != null && running -> desktopString("domain_list_sites_count", group.domains.size)
        selected.isEmpty() -> desktopString("strategy_test_no_sites")
        group == null -> desktopString("desktop_bye_strategy_site_limit", DesktopByeDpiStrategyScan.MAX_HOSTS)
        else -> null
    }
    return listOfNotNull(title, detail)
}

@Composable
private fun strategyLabels() = StrategyScaffoldLabels(
    title = desktopString("strategy_test_title"), back = desktopString("settings_back"),
    domainLists = desktopString("domain_lists_title"), savedStrategies = desktopString("saved_strategies_title"),
    fast = desktopString("scan_mode_fast"), deep = desktopString("scan_mode_deep"),
    start = desktopString("strategy_test_start"), stop = desktopString("strategy_test_stop"),
    save = desktopString("saved_strategy_save"), apply = desktopString("strategy_test_apply"),
    candidateBuilding = desktopString("evolution_phase_candidate_building"),
    initialPopulation = desktopString("evolution_phase_initial_population"),
    generation = { current, max -> desktopString("evolution_phase_generation_fmt", current, max) },
    finished = desktopString("evolution_phase_finished"), stagnating = desktopString("evolution_stagnating"),
    population = desktopString("evolution_population_label"),
)

@Composable
private fun domainLabels() = StrategyDomainListLabels(
    title = desktopString("domain_lists_title"), reset = desktopString("domain_list_reset_defaults"),
    add = desktopString("domain_list_add"), count = { desktopString("domain_list_sites_count", it) },
    delete = desktopString("domain_list_delete"), addTitle = desktopString("domain_list_add_title"),
    name = desktopString("domain_list_name_hint"), sites = desktopString("domain_list_sites_hint"),
    invalid = desktopString("domain_list_invalid_domain"), save = desktopString("domain_list_save"),
    cancel = desktopString("domain_list_cancel"),
)

@Composable
private fun savedLabels() = StrategySavedLabels(
    savedTitle = desktopString("saved_strategies_title"), addButton = desktopString("saved_strategy_add_button"),
    empty = desktopString("saved_strategies_empty"), historyTitle = desktopString("usage_history_title"),
    historyEmpty = desktopString("usage_history_empty"),
    commandEmpty = desktopString("saved_strategy_command_empty_error"),
    addTitle = desktopString("saved_strategy_add_title"), editTitle = desktopString("saved_strategy_edit_title"),
    renameHint = desktopString("saved_strategy_rename_hint"),
    commandHint = desktopString("saved_strategy_command_hint"),
    save = desktopString("saved_strategy_save"), cancel = desktopString("saved_strategy_cancel"),
    pin = desktopString("saved_strategy_pin"), unpin = desktopString("saved_strategy_unpin"),
    apply = desktopString("saved_strategy_apply"), delete = desktopString("saved_strategy_delete"),
    unverified = desktopString("strategy_staleness_unverified"),
    stale = { desktopString("strategy_staleness_stale_fmt", it) },
    fresh = { desktopString("strategy_staleness_fresh_fmt", it) },
    bestOnNetwork = desktopString("strategy_badge_best_on_network"),
    bestOtherNetwork = desktopString("strategy_badge_best_other_network"),
    justNow = desktopString("strategy_time_just_now"),
    minutesAgo = { desktopString("strategy_time_min_ago_fmt", it) },
    hoursAgo = { desktopString("strategy_time_hour_ago_fmt", it) },
    daysAgo = { desktopString("strategy_time_day_ago_fmt", it) },
)
