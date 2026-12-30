package ru.ozero.app.ui.strategy

sealed interface StrategyRunSummary {
    data class Starting(val strategies: Int, val sites: Int) : StrategyRunSummary
    data class Testing(val current: Int, val total: Int, val command: String) : StrategyRunSummary
    data class Generation(val current: Int, val total: Int, val successPercent: Int) : StrategyRunSummary
    data object Failed : StrategyRunSummary
}
