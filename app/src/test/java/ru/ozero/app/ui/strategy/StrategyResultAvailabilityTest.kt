package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w700dp-h1100dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyResultAvailabilityTest {
    @get:Rule
    val rule = createComposeRule()

    private val labels = StrategyScaffoldLabels(
        "Results", "Back", "Lists", "Saved", "Fast", "Deep", "Start", "Stop", "Save", "Apply",
        "Building", "Initial", { i, total -> "$i/$total" }, "Finished", "Stagnating", "Population", "Test settings",
    )

    @Test
    fun modeControlsReportTheirActualAvailabilityThroughoutARun() {
        val running = mutableStateOf(true)
        val deep = mutableStateOf(false)
        val changes = mutableListOf<Boolean>()
        rule.setContent {
            SharedStrategyTestScaffold(
                isRunning = running.value, strategies = emptyList(), savedStrategies = emptyList(),
                evolutionState = null, runSummary = "", settings = StrategyTestSettings(evolutionMode = deep.value),
                labels = labels, onBack = {}, onShowSheet = {},
                onModeChange = {
                    changes += it
                    deep.value = it
                },
                onRunToggle = {}, onApply = {}, onToggleSave = {},
            )
        }
        val fast = rule.onNodeWithTag("scan_mode_fast")
        val full = rule.onNodeWithTag("scan_mode_deep")
        fast.assertIsNotEnabled().assertIsSelected()
        full.assertIsNotEnabled().performClick()
        rule.runOnIdle {
            assertEquals(emptyList<Boolean>(), changes)
            running.value = false
        }
        fast.assertIsEnabled()
        full.assertIsEnabled().performClick()
        full.assertIsSelected()
        rule.runOnIdle { assertEquals(listOf(true), changes) }
    }

    @Test
    fun leaderCanBeAppliedWhileSavingIsUnavailableAndRetriedAfterRecovery() {
        val events = mutableListOf<String>()
        val first = StrategyResultPresentation(false, true, true, null)
        val states = mutableStateOf(mapOf("alpha" to first))
        rule.setContent {
            SharedStrategyTestScaffold(
                isRunning = false,
                strategies = emptyList(),
                savedStrategies = emptyList(),
                evolutionState = EvolutionUiState(
                    phase = EvolutionUiPhase.Finished, isInitializing = false,
                    topChromosomes = listOf("alpha" to 1.0, "beta" to 0.9),
                ),
                runSummary = "",
                settings = StrategyTestSettings(evolutionMode = true),
                labels = labels,
                onBack = {}, onShowSheet = {}, onModeChange = null, onRunToggle = {},
                onApply = { events += "apply:$it" }, onToggleSave = { events += "save:$it" },
                resultPresentation = states.value,
            )
        }

        val save = rule.onNodeWithTag("evolution_save_0")
        val apply = rule.onNodeWithTag("evolution_apply_0")
        save.assertIsNotEnabled()
        apply.assertIsNotEnabled()
        rule.onNodeWithTag("evolution_save_1").performScrollTo().assertIsEnabled().performClick()

        rule.runOnIdle {
            states.value = mapOf("alpha" to StrategyResultPresentation(true, true, false, "Storage unavailable"))
        }
        save.assertIsNotEnabled()
        apply.performScrollTo().assertIsEnabled().performClick()
        rule.onNodeWithText("Storage unavailable").assertExists()

        rule.runOnIdle { states.value = mapOf("alpha" to StrategyResultPresentation(true, false, true, null)) }
        rule.onNodeWithText("Storage unavailable").assertDoesNotExist()
        apply.assertIsNotEnabled()
        save.performScrollTo().assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(listOf("save:beta", "apply:alpha", "save:alpha"), events) }
    }
}
