package ru.ozero.app.ui.strategy

import ru.ozero.app.ui.strategy.SavedStrategyEditIntent as EditIntent
import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import io.mockk.mockk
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
class StrategySheetUpdatesComposeTest : StrategyScreenFixture() {
    private val fields = listOf(
        "settings_requests_per_domain",
        "settings_concurrent_limit",
        "settings_timeout",
        "settings_delay",
    )

    private fun checkbox(id: String) = compose.onNode(
        isToggleable() and hasAnyAncestor(hasTestTag("domain_list_card_$id")),
    )

    private val replacement = mockk<StrategyTestViewModel>(relaxUnitFun = true)
    private val active = mutableStateOf(model)

    private fun openBeforeReplacement(sheet: String) {
        bindModel()
        bindModel(replacement)
        compose.setContent {
            OzeroTheme {
                StrategyTestScreen(onBack = { backCount++ }, viewModel = active.value)
            }
        }
        click(sheet)
    }

    @Test
    fun savedEditorAndUnchangedHistoryFollowReplacementModelWhileOpen() {
        saved.value = listOf(SavedStrategy("same", "one command", name = "Original"))
        history.value = listOf(UsageEntry("history command"))
        openBeforeReplacement("saved_strategies_btn")
        click("saved_edit_same")
        val inputs = compose.onAllNodes(hasSetTextAction())
        inputs[0].performTextReplacement("Updated")
        update { active.value = replacement }
        inputs[0].assertTextContains("Updated")
        text(R.string.saved_strategy_save).performClick()
        click("saved_pin_same")
        click("history_apply_0")
        click("saved_delete_same")
        verifyOrder {
            replacement.onEdit(SavedStrategyEdit("same", "Updated", "one command", EditIntent.NAME_ONLY), any())
            replacement.onPinSaved("same", true)
            replacement.onApply("history command")
            replacement.onDeleteSaved("same")
        }
        verify(exactly = 0) {
            replacement.onEdit(match { it.intent != EditIntent.NAME_ONLY }, any())
            model.onEdit(any<SavedStrategyEdit>(), any())
            model.onPinSaved(any(), any())
            model.onApply(any())
            model.onDeleteSaved(any())
        }
    }

    @Test
    fun pendingDomainDialogAndExistingListDispatchOnlyToReplacementModel() {
        domains.value = listOf(DomainList("existing", "Before", listOf("before.example")))
        openBeforeReplacement("domain_lists_btn")
        click("domain_list_add_fab")
        tag("add_list_name").performTextReplacement("Pending")
        tag("add_list_sites").performTextReplacement("new.example")
        update { active.value = replacement }
        click("add_list_confirm")
        checkbox("existing").performClick()
        click("domain_list_delete_existing")
        text(R.string.domain_list_reset_defaults).performClick()
        verifyOrder {
            replacement.onAddDomainList("Pending", listOf("new.example"))
            replacement.onToggleDomainList("existing")
            replacement.onDeleteDomainList("existing")
            replacement.onResetDomainLists()
        }
        verify(exactly = 0) {
            model.onAddDomainList(any(), any())
            model.onToggleDomainList(any())
            model.onDeleteDomainList(any())
            model.onResetDomainLists()
        }
    }

    @Test
    fun settingsDraftAndCustomInputFollowReplacementModelWithoutReplayingPreviousEdits() {
        val initial = options.value.copy(useCustomStrategies = true)
        options.value = initial
        openBeforeReplacement("strategy_settings_btn")
        tag(fields.first()).performTextReplacement("12")
        tag("settings_custom_strategies").performTextReplacement("before")
        update { active.value = replacement }
        tag(fields.first()).assertTextContains("12")
        tag("settings_custom_strategies").performTextReplacement("after")
        tag("settings_save_btn").performScrollTo().performClick()
        verify(exactly = 1) { model.onSettingsChange(initial.copy(customStrategies = "before")) }
        verify(exactly = 1) { model.onSettingsChange(any()) }
        val changed = initial.copy(customStrategies = "after")
        verifyOrder {
            replacement.onSettingsChange(changed)
            replacement.onSettingsChange(changed.copy(requestsPerDomain = 12))
        }
        assertEquals(changed.copy(requestsPerDomain = 12), options.value)
    }

    @Test
    fun draftSurvivesRunningLockAndUsesLatestNonNumericOptionsOnCommit() {
        val original = options.value.copy(useCustomStrategies = true, customStrategies = "first")
        options.value = original
        render()
        click("strategy_settings_btn")
        tag(fields.first()).performTextReplacement("14")
        tag(fields.last()).performTextClearance()
        update {
            running.value = true
            summary.value = StrategyRunSummary.Testing(1, 1, "Started")
            options.value = original.copy(customStrategies = "replacement", evolutionEliteCount = 5)
        }
        val controls = listOf("settings_save_btn", "settings_use_custom_toggle", "settings_custom_strategies")
        for (field in fields + controls) {
            tag(field).assertIsNotEnabled()
        }
        tag(fields.first()).assertTextContains("14")
        tag("settings_custom_strategies").assertTextContains("replacement")
        text(R.string.strategy_settings_field_empty).assertExists()
        update { options.value = options.value.copy(evolutionMode = true) }
        tag("settings_use_custom_toggle").assertDoesNotExist()
        tag("settings_custom_strategies").assertDoesNotExist()
        update { running.value = false }
        fields.forEach { tag(it).assertIsEnabled() }
        click("settings_save_btn")
        verify(exactly = 0) { model.onSettingsChange(any()) }
        tag(fields.last()).performTextReplacement("340")
        val expected = options.value.copy(requestsPerDomain = 14, delayBetweenMs = 340)
        click("settings_save_btn")
        verify(exactly = 1) { model.onSettingsChange(expected) }
        assertEquals(expected, options.value)
        update { options.value = expected.copy(evolutionMode = false) }
        tag("settings_custom_strategies").assertIsEnabled().assertTextContains("replacement")
    }

    @Test
    fun invalidFieldRotatesAcrossOtherwiseValidDraftWithoutPartialWrites() {
        render()
        click("strategy_settings_btn")
        val valid = listOf("7", "40", "11", "230")
        fields.zip(valid).forEach { (field, value) -> tag(field).performTextReplacement(value) }
        for ((index, field) in fields.withIndex()) {
            tag(field).performTextReplacement("1.2")
            click("settings_save_btn")
            compose.onAllNodesWithText(label(R.string.strategy_settings_field_empty)).assertCountEquals(1)
            verify(exactly = 0) { model.onSettingsChange(any()) }
            tag(field).performTextReplacement(valid[index])
            text(R.string.strategy_settings_field_empty).assertDoesNotExist()
        }
        click("settings_save_btn")
        val expected = StrategyTestSettings(
            requestsPerDomain = 7,
            concurrentLimit = 40,
            timeoutSeconds = 11,
            delayBetweenMs = 230,
            evolutionMode = false,
        )
        verify(exactly = 1) { model.onSettingsChange(expected) }
        assertEquals(expected, options.value)
    }

    @Test
    fun domainReplacementAndReorderKeepToggleAndDeleteBoundToCurrentIds() {
        val fixed = DomainList("fixed", "Default", emptyList(), isBuiltIn = true)
        val custom = DomainList("local", "Local", listOf("a.example"), isActive = false)
        domains.value = listOf(fixed, custom)
        render()
        click("domain_lists_btn")
        checkbox("fixed").assertIsOn()
        checkbox("local").assertIsOff().performClick()
        text(R.string.domain_list_sites_count, 0).assertIsDisplayed()
        val sites = listOf("a.example", "b.example", "c.example", "d.example")
        val updated = custom.copy(isActive = true, domains = sites)
        update {
            domains.value = listOf(updated, fixed)
            running.value = true
        }
        checkbox("local").assertIsOn().assertIsNotEnabled()
        checkbox("fixed").assertIsNotEnabled()
        compose.onNodeWithText("a.example, b.example, c.example").assertIsDisplayed()
        text(R.string.domain_list_sites_count, 4).assertIsDisplayed()
        tag("domain_list_delete_local").assertIsNotEnabled()
        update {
            running.value = false
            domains.value = listOf(updated.copy(isBuiltIn = true), fixed.copy(isBuiltIn = false))
        }
        tag("domain_list_delete_local").assertDoesNotExist()
        checkbox("fixed").assertIsEnabled().performClick()
        click("domain_list_delete_fixed")
        update { domains.value = emptyList() }
        tag("domain_list_card_fixed").assertDoesNotExist()
        tag("domain_list_card_local").assertDoesNotExist()
        text(R.string.domain_list_reset_defaults).performClick()
        verifyOrder {
            model.onToggleDomainList("local")
            model.onToggleDomainList("fixed")
            model.onDeleteDomainList("fixed")
            model.onResetDomainLists()
        }
    }

    @Test
    fun domainDraftIgnoresIncomingListChangesAndCancellationClearsBothFields() {
        render()
        click("domain_lists_btn")
        click("domain_list_add_fab")
        tag("add_list_name").performTextReplacement("draft")
        tag("add_list_sites").performTextReplacement("one.example")
        update {
            domains.value = listOf(DomainList("arrived", "New list", listOf("two.example")))
            network.value = "mobile"
        }
        tag("add_list_name").assertTextContains("draft")
        tag("add_list_sites").assertTextContains("one.example")
        text(R.string.domain_list_cancel).performClick()
        tag("domain_list_card_arrived").assertIsDisplayed()
        click("domain_list_add_fab")
        click("add_list_confirm")
        tag("add_list_name").assertExists()
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }
        tag("add_list_name").performTextReplacement("second")
        click("add_list_confirm")
        tag("add_list_sites").assertExists()
        tag("add_list_sites").performTextReplacement("three.example")
        click("add_list_confirm")
        verify(exactly = 1) { model.onAddDomainList("second", listOf("three.example")) }
    }

    @Test
    fun editingWhilePinAndHistoryChangeKeepsOriginalIdAndUsesFreshHistoryActions() {
        val original = SavedStrategy("one", "first command", "First", addedAt = 1, bestNetworks = setOf("wifi"))
        val other = SavedStrategy("two", "second command", "Second", addedAt = 2)
        saved.value = listOf(original, other)
        history.value = listOf(UsageEntry("previous command", name = "Previous"))
        render()
        click("saved_strategies_btn")
        click("saved_edit_one")
        val inputs = compose.onAllNodes(hasSetTextAction())
        inputs[0].performTextReplacement("New title")
        inputs[1].performTextReplacement("New command")
        update {
            saved.value = listOf(original.copy(isPinned = true), other)
            history.value = listOf(UsageEntry("latest command"), UsageEntry("previous command", name = "Previous"))
            network.value = "wifi"
        }
        inputs[0].assertTextContains("New title")
        inputs[1].assertTextContains("New command")
        text(R.string.saved_strategy_save).performClick()
        verify(exactly = 1) {
            model.onEdit(SavedStrategyEdit("one", "New title", "New command", EditIntent.FULL), any())
        }
        text(R.string.strategy_badge_best_on_network).assertIsDisplayed()
        click("saved_pin_one")
        tag("history_apply_0").performScrollTo().performClick()
        update {
            network.value = "mobile"
            history.value = history.value.drop(1)
            saved.value = listOf(other)
        }
        tag("saved_item_one").assertDoesNotExist()
        tag("history_apply_1").assertDoesNotExist()
        text(R.string.strategy_badge_best_on_network).assertDoesNotExist()
        tag("history_apply_0").performScrollTo().performClick()
        verifyOrder {
            model.onPinSaved("one", false)
            model.onApply("latest command")
            model.onApply("previous command")
        }
    }

    @Test
    fun recreationKeepsSavedSheetButDiscardsUncommittedEditorAndReflectsNewData() {
        saved.value = listOf(SavedStrategy("one", "before", "Original"))
        renderForRecreation()
        click("saved_strategies_btn")
        click("saved_edit_one")
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("discarded")
        recreateWithSheet()
        tag("saved_strategies_sheet").assertIsDisplayed()
        text(R.string.saved_strategy_edit_title).assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        update {
            saved.value = listOf(SavedStrategy("one", "after", "Replacement", isPinned = true))
            history.value = listOf(UsageEntry("applied"))
        }
        click("saved_edit_one")
        compose.onAllNodes(hasSetTextAction())[1].assertTextContains("after")
        text(R.string.saved_strategy_cancel).performClick()
        click("saved_apply_one")
        verify(exactly = 1) { model.onApply("after") }
        verify(exactly = 0) { model.onEdit(any<SavedStrategyEdit>(), any()) }
    }
}
