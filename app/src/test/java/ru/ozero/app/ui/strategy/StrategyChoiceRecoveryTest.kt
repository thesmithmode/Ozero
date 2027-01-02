package ru.ozero.app.ui.strategy

import ru.ozero.app.ui.strategy.SavedStrategyEditIntent as EditIntent
import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyChoiceRecoveryTest : StrategyScreenFixture() {
    @Test
    fun scanLocksOpenEditorAndRetryCommitsTheDraftWithoutOverwritingNewCustomInput() {
        val original = options.value.copy(useCustomStrategies = true, customStrategies = "first")
        options.value = original
        render()
        click("strategy_settings_btn")
        val delay = tag("settings_delay")
        delay.performTextReplacement("1250")
        update { running.value = true }
        delay.assertIsNotEnabled().assertTextContains("1250")
        tag("settings_custom_strategies").assertIsNotEnabled()
        tag("settings_save_btn").assertIsNotEnabled()
        verify(exactly = 0) { model.onSettingsChange(any()) }

        val refreshed = original.copy(customStrategies = "updated")
        update {
            options.value = refreshed
            running.value = false
        }
        tag("settings_custom_strategies").assertIsEnabled().assertTextContains("updated")
        delay.assertIsEnabled().assertTextContains("1250")
        tag("settings_save_btn").performScrollTo().performClick()
        val committed = refreshed.copy(delayBetweenMs = 1250)
        verify(exactly = 1) { model.onSettingsChange(committed) }
        assertEquals(committed, options.value)
    }

    @Test
    fun editingPinnedStrategySurvivesAReorderAndOnlyChangesTheOriginalIdentity() {
        val first = SavedStrategy("one", "first command", "First", isPinned = true)
        val second = SavedStrategy("two", "second command", "Second")
        saved.value = listOf(first, second)
        render()
        click("saved_strategies_btn")
        click("saved_edit_one")
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performTextReplacement("Edited")
        fields[1].performTextReplacement("draft command")
        update { saved.value = listOf(second.copy(isPinned = true), first.copy(isPinned = false)) }
        fields[0].assertTextContains("Edited")
        fields[1].assertTextContains("draft command")
        text(R.string.saved_strategy_save).performClick()
        verify(exactly = 1) {
            model.onEdit(SavedStrategyEdit("one", "Edited", "draft command", EditIntent.FULL), any())
        }
        verify(exactly = 0) { model.onEdit(match { it.id == "two" }, any()) }
    }

    @Test
    fun reorderedResultsApplyTheNewWinnerAndDiscardAnEarlierProbeError() {
        val previous = StrategyResult("slow", totalRequests = 4, currentProgress = 1, lastError = "timeout")
        val winner = StrategyResult(
            "fast",
            totalRequests = 4,
            currentProgress = 4,
            successCount = 4,
            isCompleted = true,
        )
        running.value = true
        results.value = listOf(previous, winner)
        render()
        compose.onNodeWithText("1/4 · timeout").assertExists()
        update {
            running.value = false
            results.value = listOf(winner, previous.copy(isCompleted = true, lastError = null))
        }
        compose.onNodeWithText("1/4 · timeout").assertDoesNotExist()
        compose.onNodeWithText("4/4 · 100%").assertExists()
        click("strategy_save_0")
        click("strategy_apply_0")
        verifyOrder {
            model.onToggleSave("fast")
            model.onApply("fast")
        }
        verify(exactly = 0) { model.onApply("slow") }
    }
}
