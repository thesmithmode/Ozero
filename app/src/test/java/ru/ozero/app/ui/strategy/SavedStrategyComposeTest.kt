package ru.ozero.app.ui.strategy

import ru.ozero.app.ui.strategy.SavedStrategyEditIntent as EditIntent
import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.mockk.verify
import io.mockk.verifyOrder
import io.mockk.every
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SavedStrategyComposeTest : StrategyScreenFixture() {
    @Test
    fun applyToastWaitsForSuccessfulPersistence() {
        saved.value = listOf(SavedStrategy("one", "candidate", "Candidate"))
        render()
        every { model.onApply(any()) } answers { Unit }
        ShadowToast.reset()
        click("saved_strategies_btn")
        click("saved_apply_one")
        assertNull(ShadowToast.getTextOfLatestToast())

        update { applySuccess.tryEmit(Unit) }
        assertEquals(label(R.string.strategy_test_applied_toast), ShadowToast.getTextOfLatestToast())

        ShadowToast.reset()
        click("saved_apply_one")
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun savedAndHistoryExpansionAreIndependentAndRestoredWithTheSheet() {
        renderForRecreation()
        click("saved_strategies_btn")
        tag("saved_strategies_sheet").assertIsDisplayed()
        text(R.string.saved_strategies_empty).assertIsDisplayed()
        text(R.string.usage_history_empty).assertIsDisplayed()

        section(R.string.saved_strategies_title, expanded = true).performClick()
        text(R.string.saved_strategies_empty).assertDoesNotExist()
        text(R.string.usage_history_empty).assertIsDisplayed()
        recreateWithSheet()
        tag("saved_strategies_sheet").assertIsDisplayed()
        section(R.string.saved_strategies_title, expanded = false).assertIsDisplayed()
        text(R.string.saved_strategies_empty).assertDoesNotExist()
        section(R.string.usage_history_title, expanded = true).performClick()
        text(R.string.usage_history_empty).assertDoesNotExist()

        update {
            saved.value = listOf(SavedStrategy("one", "candidate", "Saved candidate"))
            history.value = listOf(UsageEntry("recent candidate"))
        }
        tag("saved_item_one").assertDoesNotExist()
        tag("history_item_0").assertDoesNotExist()
        section(R.string.saved_strategies_title, expanded = false).performClick()
        tag("saved_item_one").assertIsDisplayed()
        tag("history_item_0").assertDoesNotExist()
        section(R.string.usage_history_title, expanded = false).performClick()
        tag("history_item_0").assertIsDisplayed()
    }

    @Test
    fun pinnedThenNewestOrderAndActionsKeepTheCorrectIdentifiers() {
        val pinned = SavedStrategy("one", "old candidate", "Pinned", isPinned = true, addedAt = 1)
        val middle = SavedStrategy("two", "middle candidate", "Middle", addedAt = 2)
        val latest = SavedStrategy("three", "new candidate", "Latest", addedAt = 3)
        saved.value = listOf(middle, latest, pinned)
        render()
        click("saved_strategies_btn")

        assertOrder("one", "three", "two")
        click("saved_pin_one")
        click("saved_pin_two")
        verifyOrder {
            model.onPinSaved("one", false)
            model.onPinSaved("two", true)
        }
        update { saved.value = listOf(pinned.copy(isPinned = false), middle.copy(isPinned = true), latest) }
        assertOrder("two", "three", "one")
        click("saved_apply_three")
        assertEquals(label(R.string.strategy_test_applied_toast), ShadowToast.getTextOfLatestToast())
        click("saved_delete_one")
        verify(exactly = 1) { model.onApply("new candidate") }
        verify(exactly = 1) { model.onDeleteSaved("one") }
        update { saved.value = saved.value.filterNot { it.id == "one" } }
        tag("saved_item_one").assertDoesNotExist()
        tag("saved_item_two").assertIsDisplayed()
    }

    @Test
    fun networkAndVerificationBadgesFollowCurrentNetworkAndAge() {
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val day = 24 * hour
        saved.value = listOf(
            SavedStrategy("new", "unverified", name = "New"),
            SavedStrategy("recent", "recent", lastVerifiedAtMs = now - 2 * hour, bestNetworks = setOf("wifi")),
            SavedStrategy("old", "old", lastVerifiedAtMs = now - 8 * day, bestNetworks = setOf("cell")),
        )
        render()
        click("saved_strategies_btn")
        text(R.string.strategy_staleness_unverified).assertIsDisplayed()
        text(R.string.strategy_staleness_fresh_fmt, label(R.string.strategy_time_hour_ago_fmt, 2L)).assertIsDisplayed()
        text(R.string.strategy_staleness_stale_fmt, label(R.string.strategy_time_day_ago_fmt, 8L)).assertIsDisplayed()
        compose.onAllNodesWithText(label(R.string.strategy_badge_best_other_network)).assertCountEquals(2)
        text(R.string.strategy_badge_best_on_network).assertDoesNotExist()

        update { network.value = "wifi" }
        text(R.string.strategy_badge_best_on_network).assertIsDisplayed()
        text(R.string.strategy_badge_best_other_network).assertIsDisplayed()
        update { network.value = "other" }
        text(R.string.strategy_badge_best_on_network).assertDoesNotExist()
        compose.onAllNodesWithText(label(R.string.strategy_badge_best_other_network)).assertCountEquals(2)
    }

    @Test
    fun historyShowsRelativeTimesAndAppliesCommandInsteadOfDisplayName() {
        val now = System.currentTimeMillis()
        history.value = listOf(
            UsageEntry("first", now, "First choice"),
            UsageEntry("second", now - 5 * 60_000L),
            UsageEntry("third", now - 3 * 3_600_000L),
            UsageEntry("fourth", now - 4 * 86_400_000L, "Last choice"),
        )
        render()
        click("saved_strategies_btn")
        text(R.string.strategy_time_just_now).assertIsDisplayed()
        text(R.string.strategy_time_min_ago_fmt, 5L).assertIsDisplayed()
        text(R.string.strategy_time_hour_ago_fmt, 3L).assertIsDisplayed()
        text(R.string.strategy_time_day_ago_fmt, 4L).assertIsDisplayed()
        compose.onNodeWithText("First choice").assertIsDisplayed()
        compose.onNodeWithText("Last choice").assertIsDisplayed()
        click("history_apply_0")
        click("history_apply_1")
        click("history_apply_3")
        verifyOrder {
            model.onApply("first")
            model.onApply("second")
            model.onApply("fourth")
        }
        verify(exactly = 0) { model.onToggleSave(any()) }
    }

    @Test
    fun manualEntryRejectsWhitespaceClearsErrorOnEditAndSupportsCancel() {
        render()
        click("saved_strategies_btn")
        click("add_manual_button")
        text(R.string.saved_strategy_add_title).assertIsDisplayed()
        val fields = compose.onAllNodes(hasSetTextAction())
        fields.assertCountEquals(2)
        fields[0].performTextReplacement("Manual choice")
        fields[1].performTextReplacement("   ")
        text(R.string.saved_strategy_save).performClick()
        text(R.string.saved_strategy_command_empty_error).assertIsDisplayed()
        verify(exactly = 0) { model.onAddManual(any(), any(), any()) }

        fields[1].performTextReplacement("manual candidate")
        text(R.string.saved_strategy_command_empty_error).assertDoesNotExist()
        text(R.string.saved_strategy_save).performClick()
        text(R.string.saved_strategy_add_title).assertDoesNotExist()
        verify(exactly = 1) { model.onAddManual("Manual choice", "manual candidate", any()) }

        click("add_manual_button")
        fields[1].performTextReplacement("discard")
        text(R.string.saved_strategy_cancel).performClick()
        fields.assertCountEquals(0)
        verify(exactly = 1) { model.onAddManual(any(), any(), any()) }
        verify(exactly = 0) { model.onEdit(any<SavedStrategyEdit>(), any()) }
    }

    @Test
    fun editingPrefillsNamedAndUnnamedEntriesAndPreservesTheSelectedId() {
        val longCommand = "candidate with a name longer than thirty characters"
        saved.value = listOf(
            SavedStrategy("unnamed", longCommand),
            SavedStrategy("named", "original", "Original name"),
        )
        render()
        click("saved_strategies_btn")
        compose.onNodeWithText(longCommand.take(30)).assertIsDisplayed()
        tag("saved_edit_unnamed").performScrollTo().performClick()
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[1].assertTextContains(longCommand)
        text(R.string.saved_strategy_cancel).performClick()
        verify(exactly = 0) { model.onEdit(any<SavedStrategyEdit>(), any()) }

        click("saved_edit_named")
        fields[0].assertTextContains("Original name").performTextReplacement("Renamed")
        fields[1].assertTextContains("original").performTextReplacement("replacement")
        text(R.string.saved_strategy_save).performClick()
        fields.assertCountEquals(0)
        verify(exactly = 1) {
            model.onEdit(SavedStrategyEdit("named", "Renamed", "replacement", EditIntent.FULL), any())
        }
        verify(exactly = 0) { model.onAddManual(any(), any(), any()) }
    }

    private fun section(title: Int, expanded: Boolean) =
        compose.onNodeWithText((if (expanded) "▼ " else "▶ ") + label(title))

    private fun assertOrder(vararg ids: String) {
        val positions = ids.map { id ->
            tag("saved_item_$id").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        }
        assertTrue(
            "Unexpected order for ${ids.toList()} at $positions",
            positions.zipWithNext().all { it.first < it.second }
        )
    }
}
