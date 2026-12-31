package ru.ozero.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.SharedStrategyResultRetryChecks
import ru.ozero.app.ui.strategy.SharedStrategyTestScaffold
import ru.ozero.app.ui.strategy.StrategyResult
import ru.ozero.app.ui.strategy.StrategyScaffoldLabels
import ru.ozero.app.ui.strategy.StrategyTestSettings

@OptIn(ExperimentalTestApi::class)
class SharedStrategyScaffoldTest {
    @Test
    fun completedUnmeasuredResultDoesNotClaimZeroOfZeroAndRetriedResultShowsItsActualMeasurements() = runComposeUiTest {
        SharedStrategyResultRetryChecks(this) { content ->
            setContent { OzeroDesktopTheme(languageTag = "en") { content() } }
        }.resultRetry(labels) { block -> runOnIdle(block) }
    }

    @Test
    fun `mode run and result actions use supplied callbacks`() = runComposeUiTest {
        var settings by mutableStateOf(StrategyTestSettings(evolutionMode = false))
        var running by mutableStateOf(false)
        var applied = ""
        var saved = ""
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                SharedStrategyTestScaffold(
                    isRunning = running, strategies = listOf(StrategyResult("--example", totalRequests = 1)),
                    savedStrategies = emptyList(), evolutionState = null, runSummary = "", settings = settings,
                    labels = labels, onBack = {}, onShowSheet = {},
                    onModeChange = { settings = settings.copy(evolutionMode = it) },
                    onRunToggle = { running = !running }, onApply = { applied = it }, onToggleSave = { saved = it },
                )
            }
        }
        onNodeWithTag("strategy_apply_0").performClick()
        onNodeWithTag("strategy_save_0").performClick()
        runOnIdle {
            assertEquals("--example", applied)
            assertEquals("--example", saved)
        }
        onNodeWithTag("scan_mode_deep").performClick()
        runOnIdle { assertEquals(true, settings.evolutionMode) }
        onNodeWithTag("strategy_test_start_btn").performClick()
        onNodeWithTag("scan_mode_fast").performClick()
        runOnIdle { assertEquals(true, settings.evolutionMode) }
        onNodeWithTag("strategy_test_stop_btn").performClick()
        onNodeWithTag("scan_mode_fast").performClick()
        runOnIdle { assertEquals(false, settings.evolutionMode) }
    }

    private val labels = StrategyScaffoldLabels(
        title = "Strategy", back = "Back", domainLists = "Lists", savedStrategies = "Saved",
        fast = "Fast", deep = "Deep", start = "Start", stop = "Stop", save = "Save", apply = "Apply",
        candidateBuilding = "Building", initialPopulation = "Initial", generation = { current, max -> "$current/$max" },
        finished = "Finished", stagnating = "Stagnating", population = "Population",
    )
}
