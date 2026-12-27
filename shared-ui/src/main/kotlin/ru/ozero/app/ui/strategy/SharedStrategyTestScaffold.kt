package ru.ozero.app.ui.strategy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

data class StrategyScaffoldLabels(
    val title: String, val back: String, val domainLists: String, val savedStrategies: String,
    val fast: String, val deep: String, val start: String, val stop: String, val save: String, val apply: String,
    val candidateBuilding: String, val initialPopulation: String,
    val generation: @Composable (Int, Int) -> String,
    val finished: String, val stagnating: String, val population: String,
)

enum class SheetTarget { Saved, Settings, DomainLists }

data class StrategyResultPresentation(
    val actionsAvailable: Boolean,
    val actionsEnabled: Boolean,
    val saveEnabled: Boolean,
    val details: List<String>,
    val showDetails: String,
    val hideDetails: String,
    val saveError: String?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedStrategyTestScaffold(
    isRunning: Boolean,
    strategies: List<StrategyResult>,
    savedStrategies: List<SavedStrategy>,
    evolutionState: EvolutionUiState?,
    runSummary: String,
    settings: StrategyTestSettings?,
    labels: StrategyScaffoldLabels,
    onBack: () -> Unit,
    onShowSheet: (SheetTarget) -> Unit,
    onModeChange: ((deep: Boolean) -> Unit)?,
    onRunToggle: () -> Unit,
    onApply: (String) -> Unit,
    onToggleSave: (String) -> Unit,
    modifier: Modifier = Modifier,
    runEnabled: Boolean = true,
    domainListsEnabled: Boolean = true,
    previousLabel: String? = null,
    onPrevious: (() -> Unit)? = null,
    resultPresentation: Map<String, StrategyResultPresentation> = emptyMap(),
) {
    val isDeepMode = settings?.evolutionMode == true
    Scaffold(
        modifier = modifier.testTag("strategy_test_screen"),
        topBar = {
            TopAppBar(
                title = { Text(labels.title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = labels.back,
                        )
                    }
                },
                actions = { StrategyTopBarActions(onShowSheet, labels, domainListsEnabled, settings != null) },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).testTag("strategy_results"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(8.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onModeChange != null) {
                        ScanModeSelector(
                            labels = labels,
                            isDeep = isDeepMode,
                            enabled = !isRunning,
                            onModeChange = onModeChange,
                        )
                    }
                    Button(
                        onClick = onRunToggle,
                        enabled = runEnabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(
                                if (isRunning) "strategy_test_stop_btn" else "strategy_test_start_btn",
                            ),
                    ) {
                        Text(
                            if (isRunning) labels.stop else labels.start,
                        )
                    }
                    if (isRunning && !isDeepMode && strategies.isEmpty()) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("strategy_test_running_progress"),
                        )
                    }
                    if (runSummary.isNotBlank()) {
                        Text(
                            text = runSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (previousLabel != null && onPrevious != null) {
                        TextButton(
                            onClick = onPrevious,
                            modifier = Modifier.fillMaxWidth().testTag("strategy_previous"),
                        ) { Text(previousLabel) }
                    }
                    if (isDeepMode) {
                        evolutionState?.let { evo ->
                            EvolutionStateCard(
                                labels = labels,
                                state = evo,
                                savedStrategies = savedStrategies,
                                onApply = onApply,
                                onToggleSave = onToggleSave,
                            )
                        }
                    }
                }
            }
            if (!isDeepMode) {
                itemsIndexed(
                    items = strategies,
                    key = { index, item -> item.command + "_" + index },
                ) { index, item ->
                    StrategyRow(
                        labels = labels,
                        index = index,
                        item = item,
                        presentation = resultPresentation[item.command],
                        isSaved = savedStrategies.any { it.command == item.command },
                        onApply = { onApply(item.command) },
                        onToggleSave = { onToggleSave(item.command) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StrategyTopBarActions(
    onShowSheet: (SheetTarget) -> Unit,
    labels: StrategyScaffoldLabels,
    domainListsEnabled: Boolean,
    showSettings: Boolean,
) {
    IconButton(
        enabled = domainListsEnabled,
        onClick = { onShowSheet(SheetTarget.DomainLists) },
        modifier = Modifier.testTag("domain_lists_btn"),
    ) {
        Icon(Icons.AutoMirrored.Filled.List, contentDescription = labels.domainLists)
    }
    IconButton(
        onClick = { onShowSheet(SheetTarget.Saved) },
        modifier = Modifier.testTag("saved_strategies_btn"),
    ) {
        Icon(Icons.Filled.Star, contentDescription = labels.savedStrategies)
    }
    if (showSettings) {
        IconButton(
            onClick = { onShowSheet(SheetTarget.Settings) },
            modifier = Modifier.testTag("strategy_settings_btn"),
        ) {
            Icon(Icons.Filled.Settings, contentDescription = null)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScanModeSelector(
    labels: StrategyScaffoldLabels,
    isDeep: Boolean,
    enabled: Boolean,
    onModeChange: (deep: Boolean) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth().testTag("scan_mode_selector"),
    ) {
        SegmentedButton(
            selected = !isDeep,
            onClick = { if (enabled) onModeChange(false) },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            modifier = Modifier.testTag("scan_mode_fast"),
        ) {
            Text(labels.fast)
        }
        SegmentedButton(
            selected = isDeep,
            onClick = { if (enabled) onModeChange(true) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            modifier = Modifier.testTag("scan_mode_deep"),
        ) {
            Text(labels.deep)
        }
    }
}

@Composable
private fun EvolutionStateCard(
    labels: StrategyScaffoldLabels,
    state: EvolutionUiState,
    savedStrategies: List<SavedStrategy> = emptyList(),
    onApply: (String) -> Unit = {},
    onToggleSave: (String) -> Unit = {},
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag("evolution_state_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = when (state.phase) {
                    EvolutionUiPhase.CandidateBuilding -> labels.candidateBuilding
                    EvolutionUiPhase.InitialPopulation -> labels.initialPopulation
                    EvolutionUiPhase.Generation ->
                        labels.generation(state.generation.coerceAtLeast(1), state.maxGenerations)
                    EvolutionUiPhase.Finished -> labels.finished
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (state.isInitializing && state.evaluatingCommand == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (state.stagnationCount >= 2) {
                Text(
                    text = labels.stagnating,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (state.evaluatingCommand != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    LinearProgressIndicator(
                        progress = {
                            if (state.evaluatingTotal > 0) {
                                state.evaluatingIndex.toFloat() / state.evaluatingTotal
                            } else {
                                0f
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = state.evaluatingCommand,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.topChromosomes.isNotEmpty()) {
                EvolutionTopChromosomes(
                    labels = labels,
                    chromosomes = state.topChromosomes,
                    savedStrategies = savedStrategies,
                    onToggleSave = onToggleSave,
                    onApply = onApply,
                )
            }
        }
    }
}

@Composable
private fun EvolutionTopChromosomes(
    labels: StrategyScaffoldLabels,
    chromosomes: List<Pair<String, Double>>,
    savedStrategies: List<SavedStrategy>,
    onToggleSave: (String) -> Unit,
    onApply: (String) -> Unit,
) {
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f))
    Text(
        text = labels.population,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    chromosomes.forEachIndexed { idx, (cmd, fitness) ->
        val isSaved = savedStrategies.any { it.command == cmd }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("evolution_top_$idx"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.padding(end = 6.dp),
            ) {
                Text(
                    text = "${(fitness * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
            Text(
                text = cmd,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = { onToggleSave(cmd) },
                modifier = Modifier.testTag("evolution_save_$idx"),
            ) {
                Icon(
                    Icons.Filled.Star,
                    contentDescription = labels.save,
                    tint = if (isSaved) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    },
                )
            }
            OutlinedButton(
                onClick = { onApply(cmd) },
                modifier = Modifier.testTag("evolution_apply_$idx"),
            ) {
                Text(labels.apply)
            }
        }
    }
}

@Composable
private fun StrategyRow(
    labels: StrategyScaffoldLabels,
    index: Int,
    item: StrategyResult,
    presentation: StrategyResultPresentation?,
    isSaved: Boolean,
    onApply: () -> Unit,
    onToggleSave: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("strategy_item_$index"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = item.command,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.totalRequests > 0 && !item.isCompleted) {
                val progress = item.currentProgress.toFloat() / item.totalRequests.toFloat()
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                text = buildString {
                    if (presentation == null || item.totalRequests > 0) {
                        append("${item.currentProgress}/${item.totalRequests}")
                    }
                    if (item.avgDurationMs > 0) append(" · avg ${item.avgDurationMs} ms")
                    item.lastSite?.let { append(" · $it") }
                    item.lastError?.let {
                        if (isNotEmpty()) append(" · ")
                        append(it)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (presentation != null && presentation.details.isNotEmpty()) {
                var expanded by remember(item.command) { mutableStateOf(false) }
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) presentation.hideDetails else presentation.showDetails)
                }
                if (expanded) {
                    presentation.details.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            presentation?.saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (item.isCompleted && (presentation == null || item.totalRequests > 0)) {
                        "${item.successCount}/${item.totalRequests} · ${item.successPercentage}%"
                    } else if (item.totalRequests > 0) {
                        "${item.currentProgress}/${item.totalRequests}"
                    } else {
                        "—"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (presentation?.actionsAvailable != false) {
                    Row {
                        IconButton(
                            onClick = onToggleSave,
                            enabled = presentation?.saveEnabled != false,
                            modifier = Modifier.testTag("strategy_save_$index"),
                        ) {
                            Icon(
                                Icons.Filled.Star,
                                contentDescription = labels.save,
                                tint = if (isSaved) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                },
                            )
                        }
                        OutlinedButton(
                            onClick = onApply,
                            enabled = presentation?.actionsEnabled != false,
                            modifier = Modifier.testTag("strategy_apply_$index"),
                        ) {
                            Text(labels.apply)
                        }
                    }
                }
            }
        }
    }
}
