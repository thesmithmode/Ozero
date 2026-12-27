package ru.ozero.app.ui.strategy

enum class EvolutionUiPhase {
    CandidateBuilding,
    InitialPopulation,
    Generation,
    Finished,
}

data class EvolutionUiState(
    val phase: EvolutionUiPhase = EvolutionUiPhase.CandidateBuilding,
    val generation: Int = 0,
    val maxGenerations: Int = 0,
    val bestFitness: Double = 0.0,
    val bestSuccessRate: Double = 0.0,
    val topChromosomes: List<Pair<String, Double>> = emptyList(),
    val isInitializing: Boolean = true,
    val evaluatingIndex: Int = 0,
    val evaluatingTotal: Int = 0,
    val evaluatingCommand: String? = null,
    val stagnationCount: Int = 0,
)
