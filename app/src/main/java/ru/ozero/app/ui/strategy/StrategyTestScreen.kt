package ru.ozero.app.ui.strategy

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StrategyTestScreen(
    onBack: () -> Unit,
    viewModel: StrategyTestViewModel = hiltViewModel(),
) {
    val isRunning by viewModel.isRunning.collectAsStateWithLifecycle()
    val state = strategyScreenContent(viewModel)
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showDomainLists by rememberSaveable { mutableStateOf(false) }
    var showSaved by rememberSaveable { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    StrategyScreenFeedback(viewModel, isRunning, onBack)
    if (showSettings) {
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            sheetState = sheetState,
            modifier = Modifier.testTag("strategy_settings_sheet"),
        ) {
            SharedStrategySettingsSheet(
                settings = settings,
                onSettingsChange = viewModel::onSettingsChange,
                enabled = !isRunning,
                labels = strategySettingsLabels(),
            )
        }
    }
    if (showDomainLists) {
        SharedStrategyDomainListsSheet(
            onDismiss = { showDomainLists = false },
            labels = strategyDomainListLabels(),
            lists = state.domainLists,
            onToggle = viewModel::onToggleDomainList,
            onAdd = viewModel::onAddDomainList,
            onDelete = viewModel::onDeleteDomainList,
            onReset = viewModel::onResetDomainLists,
            enabled = !isRunning,
        )
    }
    if (showSaved) {
        SharedSavedStrategiesSheet(
            onDismiss = { showSaved = false },
            labels = strategySavedLabels(),
            strategies = state.savedStrategies,
            usageHistory = state.usageHistory,
            currentNetworkId = state.currentNetworkId,
            onApply = { cmd -> applyStrategy(context, viewModel::onApply, cmd) },
            onDelete = viewModel::onDeleteSaved,
            onPin = { id, pin -> viewModel.onPinSaved(id, pin) },
            onEdit = viewModel::onEdit,
            onAddManual = viewModel::onAddManual,
        )
    }
    StrategyTestScaffold(
        isRunning = isRunning,
        strategies = state.strategies,
        savedStrategies = state.savedStrategies,
        evolutionState = state.evolutionState,
        runSummary = strategyRunSummaryText(state.runSummary),
        settings = settings,
        onBack = onBack,
        onShowSheet = { target ->
            when (target) {
                SheetTarget.Saved -> showSaved = true
                SheetTarget.Settings -> showSettings = true
                SheetTarget.DomainLists -> showDomainLists = true
            }
        },
        onModeChange = { deep ->
            if (!isRunning) viewModel.onSettingsChange(settings.copy(evolutionMode = deep))
        },
        onRunToggle = if (isRunning) viewModel::onStop else viewModel::onStart,
        onApply = viewModel::onApply,
        onToggleSave = viewModel::onToggleSave,
    )
}

private data class StrategyScreenContent(
    val strategies: List<StrategyResult>,
    val domainLists: List<DomainList>,
    val savedStrategies: List<SavedStrategy>,
    val evolutionState: EvolutionUiState?,
    val runSummary: StrategyRunSummary?,
    val usageHistory: List<UsageEntry>,
    val currentNetworkId: String,
)

@Composable
private fun strategyScreenContent(viewModel: StrategyTestViewModel): StrategyScreenContent = StrategyScreenContent(
    strategies = viewModel.strategies.collectAsStateWithLifecycle().value,
    domainLists = viewModel.domainLists.collectAsStateWithLifecycle().value,
    savedStrategies = viewModel.savedStrategies.collectAsStateWithLifecycle().value,
    evolutionState = viewModel.evolutionState.collectAsStateWithLifecycle().value,
    runSummary = viewModel.runSummary.collectAsStateWithLifecycle().value,
    usageHistory = viewModel.usageHistory.collectAsStateWithLifecycle().value,
    currentNetworkId = viewModel.currentNetworkId.collectAsStateWithLifecycle().value,
)

@Composable
private fun StrategyScreenFeedback(viewModel: StrategyTestViewModel, isRunning: Boolean, onBack: () -> Unit) {
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()
    val domainListFailure by viewModel.domainListFailure.collectAsStateWithLifecycle()
    BackHandler {
        if (isRunning) viewModel.onStop() else onBack()
    }
    StrategyErrorDialog(viewModel, errorMessage, domainListFailure)
}

private fun applyStrategy(context: Context, onApply: (String) -> Unit, command: String) {
    onApply(command)
    Toast.makeText(context, R.string.strategy_test_applied_toast, Toast.LENGTH_SHORT).show()
}

@Composable
private fun strategyRunSummaryText(summary: StrategyRunSummary?): String = when (summary) {
    null -> ""
    is StrategyRunSummary.Starting ->
        stringResource(R.string.strategy_run_starting, summary.strategies, summary.sites)
    is StrategyRunSummary.Testing ->
        stringResource(R.string.strategy_run_testing, summary.current, summary.total, summary.command)
    is StrategyRunSummary.Generation ->
        stringResource(R.string.strategy_run_generation, summary.current, summary.total, summary.successPercent)
    StrategyRunSummary.Failed -> stringResource(R.string.strategy_run_failed)
}

@Composable
private fun StrategyErrorDialog(
    viewModel: StrategyTestViewModel,
    errorMessage: StrategyTestError?,
    domainListFailure: DomainListFailureReceipt?,
) {
    val errorText = when (errorMessage) {
        StrategyTestError.VpnRunning -> stringResource(R.string.strategy_test_vpn_running_error)
        StrategyTestError.NoSites -> stringResource(R.string.strategy_test_no_sites)
        null -> domainListFailureText(domainListFailure?.kind)
    }
    if (errorText != null) {
        val dismissError = strategyFailureDismiss(viewModel, errorMessage, domainListFailure)
        AlertDialog(
            modifier = Modifier.testTag("strategy_test_error_dialog"),
            onDismissRequest = dismissError,
            title = { Text(stringResource(R.string.error_generic)) },
            text = { Text(errorText) },
            confirmButton = {
                TextButton(onClick = dismissError) {
                    Text(stringResource(R.string.strategy_test_error_close))
                }
            },
        )
    }
}

private fun strategyFailureDismiss(
    viewModel: StrategyTestViewModel,
    scanError: StrategyTestError?,
    receipt: DomainListFailureReceipt?,
): () -> Unit = if (scanError != null) {
    viewModel::onErrorDismiss
} else {
    { receipt?.let { viewModel.onDomainListErrorDismiss(it.id) } }
}

@Composable
private fun domainListFailureText(failure: DomainListFailure?): String? = when (failure) {
    DomainListFailure.Read -> stringResource(R.string.domain_list_read_failed)
    DomainListFailure.Write -> stringResource(R.string.domain_list_write_failed)
    DomainListFailure.InvalidDomain -> stringResource(R.string.domain_list_invalid_domain)
    null -> null
}

@Composable
internal fun StrategyTestScaffold(
    isRunning: Boolean,
    strategies: List<StrategyResult>,
    savedStrategies: List<SavedStrategy>,
    evolutionState: EvolutionUiState?,
    runSummary: String,
    settings: StrategyTestSettings,
    onBack: () -> Unit,
    onShowSheet: (SheetTarget) -> Unit,
    onModeChange: (deep: Boolean) -> Unit,
    onRunToggle: () -> Unit,
    onApply: (String) -> Unit,
    onToggleSave: (String) -> Unit,
) {
    val context = LocalContext.current
    SharedStrategyTestScaffold(
        isRunning = isRunning, strategies = strategies, savedStrategies = savedStrategies,
        evolutionState = evolutionState, runSummary = runSummary, settings = settings,
        labels = strategyScaffoldLabels(),
        onBack = onBack, onShowSheet = onShowSheet, onModeChange = onModeChange,
        onRunToggle = onRunToggle,
        onApply = { command ->
            onApply(command)
            Toast.makeText(context, R.string.strategy_test_applied_toast, Toast.LENGTH_SHORT).show()
        },
        onToggleSave = onToggleSave,
    )
}

@Composable
private fun strategySettingsLabels(): StrategySettingsLabels = StrategySettingsLabels(
    title = stringResource(R.string.strategy_settings_title),
    empty = stringResource(R.string.strategy_settings_field_empty),
    requestsPerDomain = stringResource(R.string.strategy_settings_requests_per_domain),
    concurrentLimit = stringResource(R.string.strategy_settings_concurrent_limit),
    timeout = stringResource(R.string.strategy_settings_timeout),
    delay = stringResource(R.string.strategy_settings_delay),
    useCustom = stringResource(R.string.strategy_settings_use_custom),
    customStrategies = stringResource(R.string.strategy_settings_custom_strategies),
    save = stringResource(R.string.strategy_settings_save),
)

@Composable
private fun strategyDomainListLabels(): StrategyDomainListLabels = StrategyDomainListLabels(
    title = stringResource(R.string.domain_lists_title),
    reset = stringResource(R.string.domain_list_reset_defaults),
    add = stringResource(R.string.domain_list_add),
    count = { stringResource(R.string.domain_list_sites_count, it) },
    delete = stringResource(R.string.domain_list_delete),
    addTitle = stringResource(R.string.domain_list_add_title),
    name = stringResource(R.string.domain_list_name_hint),
    sites = stringResource(R.string.domain_list_sites_hint),
    invalid = stringResource(R.string.domain_list_invalid_domain),
    save = stringResource(R.string.domain_list_save),
    cancel = stringResource(R.string.domain_list_cancel),
)

@Composable
private fun strategySavedLabels(): StrategySavedLabels = StrategySavedLabels(
    savedTitle = stringResource(R.string.saved_strategies_title),
    addButton = stringResource(R.string.saved_strategy_add_button),
    empty = stringResource(R.string.saved_strategies_empty),
    historyTitle = stringResource(R.string.usage_history_title),
    historyEmpty = stringResource(R.string.usage_history_empty),
    commandEmpty = stringResource(R.string.saved_strategy_command_empty_error),
    addTitle = stringResource(R.string.saved_strategy_add_title),
    editTitle = stringResource(R.string.saved_strategy_edit_title),
    renameHint = stringResource(R.string.saved_strategy_rename_hint),
    commandHint = stringResource(R.string.saved_strategy_command_hint),
    save = stringResource(R.string.saved_strategy_save),
    cancel = stringResource(R.string.saved_strategy_cancel),
    pin = stringResource(R.string.saved_strategy_pin),
    unpin = stringResource(R.string.saved_strategy_unpin),
    apply = stringResource(R.string.saved_strategy_apply),
    delete = stringResource(R.string.saved_strategy_delete),
    unverified = stringResource(R.string.strategy_staleness_unverified),
    stale = { stringResource(R.string.strategy_staleness_stale_fmt, it) },
    fresh = { stringResource(R.string.strategy_staleness_fresh_fmt, it) },
    bestOnNetwork = stringResource(R.string.strategy_badge_best_on_network),
    bestOtherNetwork = stringResource(R.string.strategy_badge_best_other_network),
    justNow = stringResource(R.string.strategy_time_just_now),
    minutesAgo = { stringResource(R.string.strategy_time_min_ago_fmt, it) },
    hoursAgo = { stringResource(R.string.strategy_time_hour_ago_fmt, it) },
    daysAgo = { stringResource(R.string.strategy_time_day_ago_fmt, it) },
)

@Composable
private fun strategyScaffoldLabels(): StrategyScaffoldLabels = StrategyScaffoldLabels(
    title = stringResource(R.string.strategy_test_title),
    back = stringResource(R.string.settings_back),
    domainLists = stringResource(R.string.domain_lists_title),
    savedStrategies = stringResource(R.string.saved_strategies_title),
    fast = stringResource(R.string.scan_mode_fast),
    deep = stringResource(R.string.scan_mode_deep),
    start = stringResource(R.string.strategy_test_start),
    stop = stringResource(R.string.strategy_test_stop),
    save = stringResource(R.string.saved_strategy_save),
    apply = stringResource(R.string.strategy_test_apply),
    candidateBuilding = stringResource(R.string.evolution_phase_candidate_building),
    initialPopulation = stringResource(R.string.evolution_phase_initial_population),
    generation = { current, max -> stringResource(R.string.evolution_phase_generation_fmt, current, max) },
    finished = stringResource(R.string.evolution_phase_finished),
    stagnating = stringResource(R.string.evolution_stagnating),
    population = stringResource(R.string.evolution_population_label),
)
