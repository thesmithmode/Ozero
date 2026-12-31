package ru.ozero.desktop

import ru.ozero.app.ui.strategy.EvolutionUiState
import ru.ozero.app.ui.strategy.StrategyRunSummary
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult

internal data class DesktopByeDpiStrategyState(
    val running: Boolean = false,
    val cleanupPending: Boolean = false,
    val groupName: String? = null,
    val groupId: String? = null,
    val completedAtMillis: Long? = null,
    val historyWarning: HistoryWarning? = null,
    val total: Int = 0,
    val results: List<DesktopByeDpiStrategyResult> = emptyList(),
    val error: String? = null,
    val evolution: EvolutionUiState? = null,
    val generation: StrategyRunSummary.Generation? = null,
) {
    enum class HistoryWarning { READ_FAILED, SAVE_FAILED, NO_SAVED_SCAN }
}
