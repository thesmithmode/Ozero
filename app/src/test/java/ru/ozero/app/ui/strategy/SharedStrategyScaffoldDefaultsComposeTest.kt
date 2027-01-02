package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedStrategyScaffoldDefaultsComposeTest : StrategyScreenFixture() {
    @Test
    fun defaultsEnableActionsAndFinishedEvolutionRetainsWinnerActions() {
        val events = mutableListOf<String>()
        val state = mutableStateOf(
            EvolutionUiState(phase = EvolutionUiPhase.Generation, generation = 1, maxGenerations = 2),
        )
        val labels = StrategyScaffoldLabels(
            title = "Scan", back = "Back", domainLists = "Domains", savedStrategies = "Saved",
            fast = "Fast", deep = "Deep", start = "Start", stop = "Stop", save = "Save", apply = "Apply",
            candidateBuilding = "Building", initialPopulation = "Initial", generation = { a, b -> "$a/$b" },
            finished = "Finished", stagnating = "Stagnating", population = "Population", settingsTitle = "Settings",
        )
        compose.setContent {
            OzeroTheme {
                SharedStrategyTestScaffold(
                    isRunning = false, strategies = emptyList(), savedStrategies = emptyList(),
                    evolutionState = state.value, runSummary = "",
                    settings = StrategyTestSettings(evolutionMode = true),
                    labels = labels, onBack = {}, onShowSheet = { events += "$it" }, onModeChange = {},
                    onRunToggle = { events += "run" }, onApply = { events += "apply:$it" },
                    onToggleSave = { events += "save:$it" },
                )
            }
        }
        tag("domain_lists_btn").assertIsEnabled()
        tag("strategy_test_start_btn").assertIsEnabled()
        click("domain_lists_btn")
        click("strategy_settings_btn")
        click("strategy_test_start_btn")
        compose.onNodeWithText("1/2").assertIsDisplayed()
        update {
            state.value = EvolutionUiState(
                phase = EvolutionUiPhase.Finished, isInitializing = false,
                topChromosomes = listOf("winner" to 0.9),
            )
        }
        compose.onNodeWithText("1/2").assertDoesNotExist()
        compose.onNodeWithText("Finished").assertIsDisplayed()
        compose.onNodeWithText("winner").assertIsDisplayed()
        tag("evolution_apply_0").assertIsEnabled()
        tag("evolution_save_0").assertIsEnabled()
        click("evolution_apply_0")
        click("evolution_save_0")
        assertEquals(listOf("DomainLists", "Settings", "run", "apply:winner", "save:winner"), events)
    }
}
