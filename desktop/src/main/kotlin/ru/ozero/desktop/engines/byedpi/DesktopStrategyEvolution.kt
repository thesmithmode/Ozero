package ru.ozero.desktop.engines.byedpi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import ru.ozero.app.ui.strategy.EvolutionGenerationPresenter
import ru.ozero.app.ui.strategy.EvolutionUiPhase
import ru.ozero.app.ui.strategy.EvolutionUiState
import ru.ozero.app.ui.strategy.StrategyRunSummary
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.enginebyedpi.strategy.EvolutionEngine
import ru.ozero.enginebyedpi.strategy.GenePool
import ru.ozero.enginebyedpi.strategy.StrategyEvolver
import ru.ozero.enginebyedpi.strategy.toCommand

internal data class DesktopEvolutionProgress(
    val state: EvolutionUiState,
    val results: List<DesktopByeDpiStrategyResult>,
    val summary: StrategyRunSummary.Generation?,
)

internal fun EvolutionUiState.withoutActiveEvaluation(): EvolutionUiState =
    if (isInitializing || evaluatingCommand != null) copy(isInitializing = false, evaluatingCommand = null) else this

internal fun evolveStrategies(
    engine: DesktopEvolutionEngine,
    seeds: List<String>,
    hosts: List<String>,
    options: StrategyTestSettings,
    onProgress: (DesktopEvolutionProgress) -> Unit,
): DesktopEvolutionProgress {
    val pool = GenePool(seeds)
    val evolution = EvolutionEngine(
        byeDpiEngine = engine,
        probeFactory = { _, _ -> engine },
        evolver = StrategyEvolver(pool),
        pool = pool,
        sites = hosts,
        settings = options.evolutionSettings(),
    )
    val progress = DesktopEvolutionPresenter(engine, options, onProgress)
    return try {
        val best = runBlocking {
            evolution.evolve(seeds, progress::generation, progress::evaluating)
        }
        progress.finished(best.toCommand())
    } finally {
        engine.closeTrial()
    }
}

private fun StrategyTestSettings.evolutionSettings() = EvolutionEngine.EvolutionSettings(
    populationSize = evolutionPopulationSize,
    maxGenerations = evolutionMaxGenerations,
    mutationRate = evolutionMutationRate,
    eliteCount = evolutionEliteCount,
    targetFitness = evolutionTargetFitness.toDouble(),
    concurrentProbes = concurrentLimit,
    timeoutMs = timeoutSeconds * 1_000L,
)

private class DesktopEvolutionPresenter(
    private val engine: DesktopEvolutionEngine,
    options: StrategyTestSettings,
    private val publish: (DesktopEvolutionProgress) -> Unit,
) {
    private val state = MutableStateFlow<EvolutionUiState?>(
        EvolutionUiState(phase = EvolutionUiPhase.InitialPopulation, maxGenerations = options.evolutionMaxGenerations)
    )
    private val summary = MutableStateFlow<StrategyRunSummary?>(null)
    private val presenter = EvolutionGenerationPresenter(
        state, summary, options.evolutionMaxGenerations, options.evolutionPopulationSize,
    )

    fun generation(result: EvolutionEngine.GenerationResult) {
        engine.ensureReady()
        presenter.onGeneration(result)
        publish(snapshot(checkNotNull(state.value)))
    }

    fun evaluating(index: Int, total: Int, command: String) {
        engine.ensureReady()
        val current = checkNotNull(state.value).copy(
            isInitializing = false, evaluatingIndex = index + 1, evaluatingTotal = total, evaluatingCommand = command,
        )
        state.value = current
        publish(snapshot(current))
    }

    fun finished(best: String): DesktopEvolutionProgress {
        engine.ensureReady()
        val current = checkNotNull(state.value)
        val commands = (listOf(best) + current.topChromosomes.map { it.first }).distinct()
        val finished = current.withoutActiveEvaluation().copy(phase = EvolutionUiPhase.Finished, stagnationCount = 0)
        return snapshot(finished, commands)
    }

    private fun snapshot(
        current: EvolutionUiState,
        commands: List<String> = current.topChromosomes.map { it.first },
    ): DesktopEvolutionProgress {
        val measured = commands.mapNotNull(engine::measured).distinctBy { it.candidate.arguments }.take(5)
        val rows = measured.map {
            checkNotNull(it.candidate.arguments) to it.successfulSites.toDouble() / it.sites.size
        }
        return DesktopEvolutionProgress(
            current.copy(topChromosomes = rows), measured, summary.value as? StrategyRunSummary.Generation,
        )
    }
}
