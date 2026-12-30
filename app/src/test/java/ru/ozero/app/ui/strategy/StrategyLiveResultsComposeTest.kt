package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyLiveResultsComposeTest : StrategyScreenFixture() {
    @Test
    fun runSummariesUseLocalizedResourcesForEveryStatus() {
        summary.value = StrategyRunSummary.Starting(4, 3)
        render()
        text(R.string.strategy_run_starting, 4, 3).assertIsDisplayed()
        update { summary.value = StrategyRunSummary.Starting(1, 1) }
        text(R.string.strategy_run_starting, 1, 1).assertIsDisplayed()
        update { summary.value = StrategyRunSummary.Testing(2, 4, "-Ku") }
        text(R.string.strategy_run_testing, 2, 4, "-Ku").assertIsDisplayed()
        update { summary.value = StrategyRunSummary.Generation(3, 10, 75) }
        text(R.string.strategy_run_generation, 3, 10, 75).assertIsDisplayed()
        update { summary.value = StrategyRunSummary.Failed }
        text(R.string.strategy_run_failed).assertIsDisplayed()
    }

    private val first = StrategyResult("alpha", 1, 4, 2, lastSite = "one.example")
    private val second = StrategyResult("beta", 3, 3, 3, isCompleted = true)
    private val third = StrategyResult("gamma")
    private val ranking = EvolutionUiState(
        phase = EvolutionUiPhase.Generation,
        generation = 3,
        maxGenerations = 10,
        isInitializing = false,
        topChromosomes = listOf("alpha" to 0.75, "beta" to 0.5),
    )

    private fun row(tag: String, value: String) =
        compose.onNode(hasAnyAncestor(hasTestTag(tag)) and hasText(value))

    private fun progress(tag: String, value: Float) = compose.onNode(
        hasAnyAncestor(hasTestTag(tag)) and SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(value, 0f..1f),
        ),
    )

    @Test
    fun replacingHostCallbacksRetargetsExistingCommandsAndTopBarWithoutResettingMode() {
        val events = mutableListOf<String>()
        val host = mutableStateOf("first")
        val settings = mutableStateOf(StrategyTestSettings(evolutionMode = false))
        val candidates = listOf(first, second)
        val favorites = listOf(SavedStrategy("stored", second.command))
        compose.setContent {
            val owner = host.value
            OzeroTheme {
                StrategyTestScaffold(
                    isRunning = false,
                    strategies = candidates,
                    savedStrategies = favorites,
                    evolutionState = ranking,
                    runSummary = "Previous results",
                    settings = settings.value,
                    onBack = { events += "$owner:back" },
                    onShowSheet = { events += "$owner:$it" },
                    onModeChange = {
                        events += "$owner:deep=$it"
                        settings.value = settings.value.copy(evolutionMode = it)
                    },
                    onRunToggle = { events += "$owner:run" },
                    onApply = { events += "$owner:apply=$it" },
                    onToggleSave = { events += "$owner:save=$it" },
                )
            }
        }
        click("strategy_apply_1")
        click("domain_lists_btn")
        update { host.value = "second" }
        click("strategy_apply_1")
        click("strategy_save_0")
        click("strategy_settings_btn")
        click("scan_mode_deep")
        click("evolution_apply_0")
        update { host.value = "third" }
        tag("scan_mode_deep").assertIsSelected()
        click("evolution_apply_0")
        click("evolution_save_1")
        click("saved_strategies_btn")
        click("strategy_test_start_btn")
        compose.onNodeWithContentDescription(label(R.string.settings_back)).performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    "first:apply=beta", "first:DomainLists",
                    "second:apply=beta", "second:save=alpha", "second:Settings", "second:deep=true",
                    "second:apply=alpha", "third:apply=alpha", "third:save=beta", "third:Saved",
                    "third:run", "third:back",
                ),
                events,
            )
        }
    }

    @Test
    fun replacingOneCandidateKeepsTheOtherRowsAndRebindsActionsAfterSorting() {
        results.value = listOf(first, second, third)
        running.value = true
        render()
        progress("strategy_item_0", 0.5f).assertIsDisplayed()
        row("strategy_item_1", "3/3 · 100%").assertIsDisplayed()
        row("strategy_item_2", "—").assertIsDisplayed()
        click("strategy_save_1")
        update {
            saved.value = listOf(SavedStrategy("fav", "beta"))
            summary.value = StrategyRunSummary.Testing(1, 2, "Round one")
            val next = first.copy(currentProgress = 3, lastSite = null, lastError = "retry")
            results.value = listOf(next, second, third)
        }
        progress("strategy_item_0", 0.75f).assertIsDisplayed()
        row("strategy_item_0", "3/4 · retry").assertIsDisplayed()
        compose.onNodeWithText("2/4 · one.example").assertDoesNotExist()
        click("strategy_apply_1")
        val completed = first.copy(currentProgress = 4, successCount = 2, isCompleted = true)
        update {
            results.value = listOf(second, completed)
            running.value = false
            summary.value = null
        }
        tag("strategy_item_2").assertDoesNotExist()
        text(R.string.strategy_run_testing, 1, 2, "Round one").assertDoesNotExist()
        row("strategy_item_0", "beta").assertIsDisplayed()
        row("strategy_item_1", "2/4 · 50%").assertIsDisplayed()
        click("strategy_save_0")
        click("strategy_apply_1")
        verifyOrder {
            model.onToggleSave("beta")
            model.onApply("beta")
            model.onToggleSave("beta")
            model.onApply("alpha")
        }
    }

    @Test
    fun duplicateCommandsRetainIndependentProgressAndCollapseToOneFinishedRow() {
        val duplicate = first.copy(currentProgress = 1, lastSite = null, avgDurationMs = 45)
        results.value = listOf(first, duplicate)
        render()
        compose.onAllNodesWithText("alpha").assertCountEquals(2)
        progress("strategy_item_0", 0.5f).assertIsDisplayed()
        progress("strategy_item_1", 0.25f).assertIsDisplayed()
        row("strategy_item_1", "1/4 · avg 45 ms").assertIsDisplayed()
        click("strategy_save_1")
        update {
            saved.value = listOf(SavedStrategy("other", "beta"), SavedStrategy("match", "alpha"))
            results.value = listOf(duplicate.copy(isCompleted = true, successCount = 1))
        }
        tag("strategy_item_1").assertDoesNotExist()
        row("strategy_item_0", "1/4 · 25%").assertIsDisplayed()
        progress("strategy_item_0", 0.25f).assertDoesNotExist()
        click("strategy_apply_0")
        update { results.value = listOf(third.copy(isCompleted = true)) }
        row("strategy_item_0", "0/0 · 0%").assertIsDisplayed()
        compose.onNodeWithText("alpha").assertDoesNotExist()
        verify(exactly = 1) { model.onToggleSave("alpha") }
        verify(exactly = 1) { model.onApply("alpha") }
    }

    @Test
    fun reorderedEvolutionLeadersRebindExistingButtonsAndClearObsoleteProgress() {
        options.value = options.value.copy(evolutionMode = true)
        evolution.value = ranking
        running.value = true
        val restoration = render()
        click("evolution_save_0")
        val evaluating = ranking.copy(
            evaluatingCommand = "next candidate",
            evaluatingIndex = 2,
            evaluatingTotal = 8,
            stagnationCount = 3,
        )
        update {
            saved.value = listOf(SavedStrategy("id", "alpha"))
            evolution.value = evaluating
        }
        progress("evolution_state_card", 0.25f).assertIsDisplayed()
        text(R.string.evolution_stagnating).assertIsDisplayed()
        row("evolution_top_0", "75%").assertIsDisplayed()
        update {
            evolution.value = evaluating.copy(
                generation = 4,
                stagnationCount = 0,
                evaluatingCommand = null,
                topChromosomes = listOf("beta" to 0.875, "alpha" to 0.75),
            )
        }
        text(R.string.evolution_stagnating).assertDoesNotExist()
        progress("evolution_state_card", 0.25f).assertDoesNotExist()
        row("evolution_top_0", "87%").assertIsDisplayed()
        row("evolution_top_1", "alpha").assertIsDisplayed()
        click("evolution_save_1")
        click("evolution_apply_0")
        update { evolution.value = ranking.copy(topChromosomes = emptyList()) }
        tag("evolution_apply_0").assertDoesNotExist()
        text(R.string.evolution_population_label).assertDoesNotExist()
        restoration.emulateSavedInstanceStateRestore()
        update {
            running.value = false
            evolution.value = ranking.copy(phase = EvolutionUiPhase.Finished, topChromosomes = listOf("gamma" to 1.0))
        }
        tag("evolution_top_1").assertDoesNotExist()
        row("evolution_top_0", "100%").assertIsDisplayed()
        click("evolution_apply_0")
        verify(exactly = 2) { model.onToggleSave("alpha") }
        verifyOrder {
            model.onApply("beta")
            model.onApply("gamma")
        }
        verify(exactly = 0) { model.onStart() }
    }

    @Test
    fun inactiveCollectorResumesAtLastSnapshotWithoutStartingAnotherRun() {
        results.value = listOf(first)
        running.value = true
        render()
        row("strategy_item_0", "alpha").assertIsDisplayed()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        results.value = listOf(third)
        summary.value = StrategyRunSummary.Testing(1, 2, "Intermediate")
        results.value = listOf(second)
        summary.value = StrategyRunSummary.Testing(2, 2, "Completed offline")
        running.value = false
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        tag("strategy_test_start_btn").assertIsDisplayed()
        text(R.string.strategy_run_testing, 2, 2, "Completed offline").assertIsDisplayed()
        text(R.string.strategy_run_testing, 1, 2, "Intermediate").assertDoesNotExist()
        row("strategy_item_0", "beta").assertIsDisplayed()
        click("strategy_apply_0")
        verify(exactly = 1) { model.onApply("beta") }
        verify(exactly = 0) { model.onStart() }
        verify(exactly = 0) { model.onStop() }
        assertEquals(0, backCount)
    }

    @Test
    fun replacingAnOpenErrorThenSwitchingModesShowsOnlyTheLatestDataForEachMode() {
        results.value = listOf(first)
        evolution.value = ranking
        error.value = StrategyTestError.NoSites
        render()
        text(R.string.strategy_test_no_sites).assertIsDisplayed()
        update {
            error.value = StrategyTestError.VpnRunning
            results.value = listOf(second)
            summary.value = StrategyRunSummary.Testing(1, 1, "Updated")
        }
        text(R.string.strategy_test_no_sites).assertDoesNotExist()
        text(R.string.strategy_test_vpn_running_error).assertIsDisplayed()
        text(R.string.strategy_test_error_close).performClick()
        click("scan_mode_deep")
        row("evolution_top_1", "beta").assertIsDisplayed()
        tag("strategy_item_0").assertDoesNotExist()
        update {
            results.value = listOf(third)
            evolution.value = null
        }
        tag("evolution_state_card").assertDoesNotExist()
        click("scan_mode_fast")
        tag("scan_mode_fast").assertIsSelected()
        row("strategy_item_0", "gamma").assertIsDisplayed()
        text(R.string.strategy_run_testing, 1, 1, "Updated").assertIsDisplayed()
        verify(exactly = 1) { model.onErrorDismiss() }
        verify(exactly = 0) { model.onApply(any()) }
    }
}
