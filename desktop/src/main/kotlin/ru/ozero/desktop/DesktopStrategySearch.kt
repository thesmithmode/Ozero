package ru.ozero.desktop

import javax.swing.SwingUtilities
import ru.ozero.app.ui.strategy.StrategyTestSettings
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiProbeDomainList
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCandidate
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyHistory
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.engines.byedpi.DesktopEvolutionProgress
import ru.ozero.enginebyedpi.strategy.ByeDpiKnownSeeds

internal class DesktopStrategySearch(
    private val app: DesktopAppState,
    private val reservation: AutoCloseable,
    private val group: DesktopByeDpiProbeDomainList,
    private val options: StrategyTestSettings,
) {
    fun run(pinned: List<String>) {
        val custom = options.useCustomStrategies && options.customStrategies.isNotBlank()
        val candidates = if (custom) customCandidates() else DesktopByeDpiStrategyCatalog.candidates()
        if (options.evolutionMode) {
            val catalog = candidates.mapNotNull { it.arguments }
            val seeds = (pinned + catalog + ByeDpiKnownSeeds.commands).distinct()
            val completed = app.byeDpiStrategyScan.evolve(seeds, group.domains, options) { publish(it) }
            if (completed != null) publish(completed, System.currentTimeMillis())
        } else {
            runQuick(candidates, custom)
        }
    }

    private fun publish(progress: DesktopEvolutionProgress, completion: Long? = null) {
        update {
            copy(
                results = progress.results, evolution = progress.state,
                generation = progress.summary, completedAtMillis = completion,
            )
        }
    }

    private fun runQuick(candidates: List<DesktopByeDpiStrategyCandidate>, custom: Boolean) {
        update { copy(total = candidates.size) }
        val measured = mutableListOf<DesktopByeDpiStrategyResult>()
        val complete = app.byeDpiStrategyScan.quick(candidates, group.domains, options) { result ->
            measured += result
            update { copy(results = results + result) }
        }
        if (!complete || measured.size != candidates.size) return
        val timestamp = System.currentTimeMillis()
        if (custom) {
            update { copy(completedAtMillis = timestamp) }
        } else {
            saveHistory(DesktopByeDpiStrategyHistory(group.id, timestamp, measured.toList()))
        }
    }

    private fun customCandidates(): List<DesktopByeDpiStrategyCandidate> =
        options.customStrategies.lineSequence().map(String::trim).filter(String::isNotEmpty)
            .map(DesktopByeDpiStrategyCatalog::candidate).distinctBy { it.arguments ?: it.original }.toList()

    private fun saveHistory(snapshot: DesktopByeDpiStrategyHistory) {
        val saved = runCatching { app.byeDpiStrategyHistoryStore.save(snapshot) }.isSuccess
        update {
            app.byeDpiStrategyHistoryChecked = true
            copy(
                completedAtMillis = snapshot.completedAtMillis,
                historyWarning = if (saved) null else DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED,
            )
        }
    }

    private fun update(change: DesktopByeDpiStrategyState.() -> DesktopByeDpiStrategyState) {
        SwingUtilities.invokeLater {
            if (app.byeDpiStrategyReservation === reservation) {
                app.byeDpiStrategyState = app.byeDpiStrategyState.change()
            }
        }
    }
}
