package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1050dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyScanComposeTest : StrategyScreenFixture() {
    @Test
    fun modeChangesPreserveOptionsAndRunningScanRejectsBothModeChanges() {
        val fast = StrategyTestSettings(evolutionMode = false, requestsPerDomain = 7, delayBetweenMs = 80)
        options.value = fast
        render()
        tag("scan_mode_fast").assertIsSelected()
        tag("scan_mode_deep").assertIsNotSelected()

        click("scan_mode_deep")
        tag("scan_mode_deep").assertIsSelected()
        click("strategy_test_start_btn")
        tag("strategy_test_running_progress").assertDoesNotExist()
        click("scan_mode_fast")
        tag("scan_mode_deep").assertIsSelected()
        click("strategy_test_stop_btn")
        click("scan_mode_fast")
        click("strategy_test_start_btn")
        tag("strategy_test_running_progress").assertIsDisplayed()
        click("scan_mode_deep")
        tag("scan_mode_fast").assertIsSelected()
        click("strategy_test_stop_btn")

        tag("strategy_test_start_btn").assertIsDisplayed()
        tag("strategy_test_running_progress").assertDoesNotExist()
        verify(exactly = 2) { model.onSettingsChange(any()) }
        verifyOrder {
            model.onSettingsChange(fast.copy(evolutionMode = true))
            model.onStart()
            model.onStop()
            model.onSettingsChange(fast)
            model.onStart()
            model.onStop()
        }
    }

    @Test
    fun systemBackStopsRunningScanBeforeNavigatingAndRestorationDoesNotRestartIt() {
        val restoration = render()
        click("strategy_test_start_btn")
        update {
            results.value = listOf(StrategyResult("candidate", currentProgress = 1, totalRequests = 4))
            summary.value = StrategyRunSummary.Testing(1, 2, "One probe completed")
        }
        restoration.emulateSavedInstanceStateRestore()
        tag("strategy_test_stop_btn").assertIsDisplayed()
        text(R.string.strategy_run_testing, 1, 2, "One probe completed").assertIsDisplayed()
        assertProgress(0.25f)
        verify(exactly = 1) { model.onStart() }

        update { compose.activity.onBackPressedDispatcher.onBackPressed() }
        verify(exactly = 1) { model.onStop() }
        assertEquals(0, backCount)
        tag("strategy_test_start_btn").assertIsDisplayed()
        tag("strategy_item_0").assertIsDisplayed()
        update { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, backCount)
        compose.onNodeWithContentDescription(label(R.string.settings_back)).performClick()
        assertEquals(2, backCount)
        verify(exactly = 1) { model.onStop() }
    }

    @Test
    fun vpnAndMissingSiteErrorsCanBeDismissedWithoutLosingPreviousResults() {
        results.value = listOf(StrategyResult("previous", 2, 3, 3, isCompleted = true))
        render()
        val cases = listOf(
            StrategyTestError.VpnRunning to R.string.strategy_test_vpn_running_error,
            StrategyTestError.NoSites to R.string.strategy_test_no_sites,
        )
        cases.forEach { (problem, message) ->
            update { error.value = problem }
            tag("strategy_test_error_dialog").assertIsDisplayed()
            text(R.string.error_generic).assertIsDisplayed()
            text(message).assertIsDisplayed()
            text(R.string.strategy_test_error_close).performClick()
            tag("strategy_test_error_dialog").assertDoesNotExist()
            compose.onNodeWithText("2/3 · 66%").assertIsDisplayed()
        }
        verify(exactly = 2) { model.onErrorDismiss() }
        verify(exactly = 0) { model.onStart() }
        verify(exactly = 0) { model.onApply(any()) }
    }

    @Test
    fun partialResultsReplaceSpinnerClampProgressAndExposeFinalScores() {
        running.value = true
        render()
        tag("strategy_test_running_progress").assertIsDisplayed()
        val probing = StrategyResult(
            command = "first candidate",
            currentProgress = 2,
            totalRequests = 4,
            avgDurationMs = 125,
            lastSite = "probe.example",
            lastError = "timeout",
        )
        update { results.value = listOf(probing, StrategyResult("waiting")) }
        tag("strategy_test_running_progress").assertDoesNotExist()
        compose.onNodeWithText("2/4 · avg 125 ms · probe.example · timeout").assertIsDisplayed()
        compose.onNodeWithText("2/4").assertIsDisplayed()
        compose.onNodeWithText("0/0").assertIsDisplayed()
        compose.onNodeWithText("—").assertIsDisplayed()
        assertProgress(0.5f)
        update { results.value = listOf(probing.copy(currentProgress = 6)) }
        assertProgress(1f)
        update { results.value = listOf(probing.copy(currentProgress = -1)) }
        assertProgress(0f)

        update {
            running.value = false
            summary.value = StrategyRunSummary.Testing(2, 2, "Two strategies evaluated")
            results.value = listOf(
                probing.copy(successCount = 3, currentProgress = 4, isCompleted = true),
                StrategyResult("second candidate", totalRequests = 3, currentProgress = 3, isCompleted = true),
            )
            saved.value = listOf(SavedStrategy("stored", probing.command))
        }
        text(R.string.strategy_run_testing, 2, 2, "Two strategies evaluated").assertIsDisplayed()
        compose.onNodeWithText("3/4 · 75%").assertIsDisplayed()
        compose.onNodeWithText("0/3 · 0%").assertIsDisplayed()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertDoesNotExist()
        click("strategy_save_0")
        click("strategy_save_1")
        click("strategy_apply_1")
        verifyOrder {
            model.onToggleSave(probing.command)
            model.onToggleSave("second candidate")
            model.onApply("second candidate")
        }
        assertEquals(label(R.string.strategy_test_applied_toast), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun evolutionShowsInitializationProgressStagnationAndRankedWinnersOnlyInDeepMode() {
        options.value = StrategyTestSettings(evolutionMode = true)
        running.value = true
        results.value = listOf(StrategyResult("fast result"))
        render()
        tag("strategy_item_0").assertDoesNotExist()
        tag("evolution_state_card").assertDoesNotExist()
        update { evolution.value = EvolutionUiState() }
        text(R.string.evolution_phase_candidate_building).assertIsDisplayed()
        tag("evolution_top_0").assertDoesNotExist()

        update { evolution.value = EvolutionUiState(phase = EvolutionUiPhase.InitialPopulation) }
        text(R.string.evolution_phase_initial_population).assertIsDisplayed()
        val evaluating = EvolutionUiState(
            phase = EvolutionUiPhase.Generation,
            maxGenerations = 12,
            isInitializing = false,
            evaluatingCommand = "active candidate",
            stagnationCount = 1,
        )
        update { evolution.value = evaluating }
        text(R.string.evolution_phase_generation_fmt, 1, 12).assertIsDisplayed()
        text(R.string.evolution_stagnating).assertDoesNotExist()
        compose.onNodeWithText("active candidate").assertIsDisplayed()
        assertProgress(0f)
        update {
            evolution.value = evaluating.copy(
                generation = 5,
                stagnationCount = 2,
                evaluatingIndex = 3,
                evaluatingTotal = 4
            )
        }
        text(R.string.evolution_phase_generation_fmt, 5, 12).assertIsDisplayed()
        text(R.string.evolution_stagnating).assertIsDisplayed()
        assertProgress(0.75f)

        update {
            running.value = false
            saved.value = listOf(SavedStrategy("pinned", "winner", isPinned = true))
            evolution.value = EvolutionUiState(
                phase = EvolutionUiPhase.Finished,
                isInitializing = false,
                topChromosomes = listOf("winner" to 0.999, "runner up" to 0.5),
            )
        }
        text(R.string.evolution_phase_finished).assertIsDisplayed()
        text(R.string.evolution_population_label).assertIsDisplayed()
        compose.onNodeWithText("active candidate").assertDoesNotExist()
        compose.onNodeWithText("99%").assertIsDisplayed()
        compose.onNodeWithText("50%").assertIsDisplayed()
        click("evolution_save_1")
        click("evolution_apply_0")
        verify(exactly = 1) { model.onToggleSave("runner up") }
        verify(exactly = 1) { model.onApply("winner") }
        assertEquals(label(R.string.strategy_test_applied_toast), ShadowToast.getTextOfLatestToast())

        click("scan_mode_fast")
        tag("evolution_state_card").assertDoesNotExist()
        compose.onNodeWithText("fast result").assertIsDisplayed()
    }

    private fun assertProgress(fraction: Float) {
        compose.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(fraction, 0f..1f),
            ),
        ).assertIsDisplayed()
    }
}
