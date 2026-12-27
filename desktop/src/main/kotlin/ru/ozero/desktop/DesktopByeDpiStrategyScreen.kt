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
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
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
    var sheet by remember { mutableStateOf<SheetTarget?>(null) }
    var failedCommand by remember { mutableStateOf<String?>(null) }
    val failure = desktopString("desktop_bye_strategy_library_failed")
    val ranked = remember(state.results) { state.results.sortedWith(desktopByeDpiStrategyRank) }
    val library = remember(saved.entries) { savedStrategies(saved) }
    val currentIncomplete = state.groupId != null && state.completedAtMillis == null
    val saveFailed = state.historyWarning == DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED
    val showDetails = desktopString("desktop_bye_strategy_details")
    val hideDetails = desktopString("desktop_bye_strategy_hide")
    val unsupported = desktopString("desktop_bye_strategy_unsupported")
    val startFailed = desktopString("desktop_bye_strategy_start_failed")
    val results = remember(ranked, unsupported, startFailed) { strategyResults(ranked, unsupported, startFailed) }
    val presentation = remember(ranked, editable, failedCommand, showDetails, hideDetails, failure) {
        strategyPresentation(ranked, editable, failedCommand, showDetails, hideDetails, failure)
    }

    SharedStrategyTestScaffold(
        modifier = modifier,
        isRunning = busy,
        strategies = results,
        savedStrategies = library,
        evolutionState = null,
        settings = null,
        onModeChange = null,
        labels = strategyLabels(),
        runSummary = strategySummary(state, selectedGroups, group, availableGroups != null, canStart),
        runEnabled = busy || (canStart && group != null),
        domainListsEnabled = !busy && availableGroups != null,
        onBack = onBack,
        onShowSheet = { sheet = it },
        onRunToggle = { if (busy) onStop() else onStart(groupId) },
        onApply = { command ->
            ranked.singleOrNull { it.candidate.arguments == command && it.successfulSites > 0 }
                ?.takeIf { editable }?.let(onApply)
        },
        onToggleSave = { command ->
            if (presentation[command]?.saveEnabled == true && presentation[command]?.actionsAvailable == true) {
                failedCommand = if (toggleSavedStrategy(saved, command)) null else command
            }
        },
        resultPresentation = presentation,
        previousLabel = desktopString("desktop_bye_strategy_previous").takeIf {
            !busy && (currentIncomplete || saveFailed)
        },
        onPrevious = {
            groupsPicked = false
            onShowPrevious()
        },
    )
    if (sheet == SheetTarget.DomainLists && availableGroups != null) {
        SharedStrategyDomainListsSheet(
            onDismiss = { sheet = null },
            labels = domainLabels(),
            lists = availableGroups.map {
                DomainList(it.id, it.name, it.domains, isActive = it.id in selectedGroups, isBuiltIn = true)
            },
            enabled = !busy,
            onToggle = { id ->
                selectedGroups = if (id in selectedGroups) selectedGroups - id else selectedGroups + id
                groupsPicked = true
            },
            onAdd = null,
            onDelete = null,
            onReset = {
                selectedGroups = DesktopByeDpiStrategyCatalog.defaultGroups
                groupsPicked = true
            },
        )
    }
    if (sheet == SheetTarget.Saved) {
        var actionFailed by remember { mutableStateOf(false) }
        var editFailed by remember { mutableStateOf(false) }
        val edit: (String?, String, String) -> Unit = { id, name, args ->
            editFailed = !saved.edit(id, name, args)
            if (!editFailed) {
                actionFailed = false
                failedCommand = null
            }
        }
        SharedSavedStrategiesSheet(
            onDismiss = { sheet = null },
            labels = savedLabels(),
            strategies = library,
            usageHistory = null,
            currentNetworkId = null,
            activeCommand = saved.activeArgs,
            activeLabel = desktopString("desktop_bye_strategy_active"),
            editable = editable,
            editorLimits = StrategyEditorLimits(name = 80, command = 16_384),
            onApply = { command ->
                saved.entries.singleOrNull { it.args == command }?.let { actionFailed = !saved.apply(it.id) }
            },
            onDelete = { actionFailed = !saved.delete(it) },
            onPin = { id, pin -> actionFailed = !saved.pin(id, pin) },
            onEdit = edit,
            onAddManual = { name, args -> edit(null, name, args) },
            saveError = { failure.takeIf { editFailed } },
            actionError = failure.takeIf { actionFailed },
        )
    }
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
    showDetails: String,
    hideDetails: String,
    failure: String,
): Map<String, StrategyResultPresentation> = ranked.associate { result ->
    val command = result.candidate.arguments ?: result.candidate.original
    command to StrategyResultPresentation(
        actionsAvailable = result.successfulSites > 0 && result.candidate.arguments != null,
        actionsEnabled = editable,
        saveEnabled = editable,
        details = result.sites.map { site ->
            "${site.host}: ${site.status?.let { "HTTP $it" } ?: site.failure?.name ?: "—"}"
        },
        showDetails = showDetails,
        hideDetails = hideDetails,
        saveError = failure.takeIf { failedCommand == command },
    )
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
private fun strategySummary(
    state: DesktopByeDpiStrategyState,
    selected: Set<String>,
    group: DesktopByeDpiProbeDomainList?,
    assetsAvailable: Boolean,
    canStart: Boolean,
): String {
    val lines = mutableListOf<String>()
    val showSelection = state.running || state.cleanupPending || state.groupId != null || state.results.isNotEmpty()
    if (assetsAvailable && showSelection) {
        lines += DesktopByeDpiStrategyCatalog.choices.firstOrNull { selected == setOf(it.first) }?.second
            ?: "${desktopString("domain_lists_title")} (${selected.size})"
    }
    when {
        group != null && showSelection -> desktopString("domain_list_sites_count", group.domains.size)
        !assetsAvailable -> desktopString("desktop_bye_strategy_assets_missing")
        selected.isEmpty() -> desktopString("strategy_test_no_sites")
        group == null -> desktopString("desktop_bye_strategy_site_limit", DesktopByeDpiStrategyScan.MAX_HOSTS)
        else -> ""
    }.takeIf { it.isNotEmpty() }?.let { lines += it }
    if (!state.running && !state.cleanupPending && !canStart) lines += desktopString("strategy_test_vpn_running_error")
    if (state.total > 0) lines += "${state.groupName.orEmpty()} · ${state.results.size} / ${state.total}"
    state.completedAtMillis?.let {
        val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
            .withLocale(Locale.forLanguageTag(LocalDesktopLanguageTag.current))
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
        lines += desktopString("desktop_bye_strategy_history", date)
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
