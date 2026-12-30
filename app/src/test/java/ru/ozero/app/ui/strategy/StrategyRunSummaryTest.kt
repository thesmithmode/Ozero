package ru.ozero.app.ui.strategy

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import ru.ozero.enginebyedpi.strategy.EvolutionEngine
import kotlin.test.assertEquals

class StrategyRunSummaryTest {
    @Test
    fun generationKeepsNumbersAsDataForTheCurrentUiLocale() {
        val state = MutableStateFlow<EvolutionUiState?>(null)
        val summary = MutableStateFlow<StrategyRunSummary?>(null)
        val presenter = EvolutionGenerationPresenter(state, summary, 10, 4)

        presenter.onGeneration(
            EvolutionEngine.GenerationResult(
                generation = 3,
                best = emptyList(),
                bestFitness = 0.8,
                bestSuccessRate = 0.75,
                population = emptyList(),
            ),
        )

        assertEquals(StrategyRunSummary.Generation(3, 10, 75), summary.value)
    }
}
