package ru.ozero.app.ui.strategy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import ru.ozero.enginebyedpi.strategy.EvolutionEngine
import ru.ozero.enginebyedpi.strategy.toCommand

internal class EvolutionGenerationPresenter(
    private val state: MutableStateFlow<EvolutionUiState?>,
    private val summary: MutableStateFlow<StrategyRunSummary?>,
    private val maxGenerations: Int,
    private val populationSize: Int,
) {
    fun onGeneration(result: EvolutionEngine.GenerationResult) {
        state.update { current ->
            EvolutionUiState(
                phase = EvolutionUiPhase.Generation,
                generation = result.generation,
                maxGenerations = maxGenerations,
                bestFitness = result.bestFitness,
                bestSuccessRate = result.bestSuccessRate,
                topChromosomes = result.populationSuccessRates
                    .sortedByDescending { it.second }
                    .take(5)
                    .map { it.first.toCommand() to it.second },
                isInitializing = false,
                evaluatingIndex = current?.evaluatingIndex ?: 0,
                evaluatingTotal = populationSize,
                evaluatingCommand = current?.evaluatingCommand,
                stagnationCount = result.stagnationCount,
            )
        }
        val successPct = (result.bestSuccessRate * 100).toInt()
        summary.value = StrategyRunSummary.Generation(result.generation, maxGenerations, successPct)
    }
}
