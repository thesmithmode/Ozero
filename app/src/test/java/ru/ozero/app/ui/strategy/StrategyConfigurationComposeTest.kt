package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import io.mockk.verify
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
class StrategyConfigurationComposeTest : StrategyScreenFixture() {
    private val fields = listOf(
        "settings_requests_per_domain",
        "settings_concurrent_limit",
        "settings_timeout",
        "settings_delay",
    )

    @Test
    fun invalidNumericFieldsBlockSavingUntilAllFourAreCorrectedAndClamped() {
        render()
        click("strategy_settings_btn")
        tag("strategy_settings_sheet").assertIsDisplayed()
        fields.forEach { tag(it).performTextClearance() }
        assertFieldErrors(4)
        click("settings_save_btn")
        verify(exactly = 0) { model.onSettingsChange(any()) }

        fields.forEach { tag(it).performTextReplacement("invalid") }
        assertFieldErrors(0)
        click("settings_save_btn")
        assertFieldErrors(4)
        verify(exactly = 0) { model.onSettingsChange(any()) }

        fields.zip(listOf("21", "-1", "25", "6000")).forEachIndexed { index, (field, draft) ->
            tag(field).performTextReplacement(draft)
            assertFieldErrors(3 - index)
            click("settings_save_btn")
            if (index < 3) verify(exactly = 0) { model.onSettingsChange(any()) }
        }
        val high = StrategyTestSettings(
            evolutionMode = false,
            requestsPerDomain = 20,
            concurrentLimit = 1,
            timeoutSeconds = 15,
            delayBetweenMs = 5000,
        )
        verify(exactly = 1) { model.onSettingsChange(high) }
        fields.zip(listOf("0", "100", "-1", "-80")).forEach { (field, draft) ->
            tag(field).performTextReplacement(draft)
        }
        click("settings_save_btn")
        val low = high.copy(requestsPerDomain = 1, concurrentLimit = 50, timeoutSeconds = 1, delayBetweenMs = 0)
        verify(exactly = 1) { model.onSettingsChange(low) }
        verify(exactly = 2) { model.onSettingsChange(any()) }
    }

    @Test
    fun restoredSettingsSheetKeepsUnsavedNumbersAndValidationWithoutCommitting() {
        renderForRecreation()
        click("strategy_settings_btn")
        tag(fields[0]).performTextReplacement("9")
        tag(fields[1]).performTextClearance()
        assertFieldErrors(1)
        recreateWithSheet()

        tag("strategy_settings_sheet").assertIsDisplayed()
        tag(fields[0]).assertTextContains("9")
        assertFieldErrors(1)
        verify(exactly = 0) { model.onSettingsChange(any()) }
        tag(fields[1]).performTextReplacement("8")
        click("settings_save_btn")
        verify(exactly = 1) {
            model.onSettingsChange(
                StrategyTestSettings(evolutionMode = false, requestsPerDomain = 9, concurrentLimit = 8)
            )
        }
    }

    @Test
    fun customStrategyInputSurvivesToggleAndIsHiddenInDeepMode() {
        render()
        click("strategy_settings_btn")
        tag("settings_use_custom_toggle").assertIsOff()
        tag("settings_custom_strategies").assertDoesNotExist()
        click("settings_use_custom_toggle")
        val commands = "first candidate\nsecond candidate"
        tag("settings_custom_strategies").performTextReplacement(commands)
        compose.waitForIdle()
        assertEquals(commands, options.value.customStrategies)
        click("settings_use_custom_toggle")
        tag("settings_custom_strategies").assertDoesNotExist()
        click("settings_use_custom_toggle")
        tag("settings_custom_strategies").assertTextContains(commands)
        update { running.value = true }
        fields.forEach { tag(it).assertIsNotEnabled() }
        tag("settings_use_custom_toggle").assertIsOn().assertIsNotEnabled()
        tag("settings_custom_strategies").assertIsNotEnabled()
        tag("settings_save_btn").assertIsNotEnabled()
        update {
            running.value = false
            options.value = options.value.copy(evolutionMode = true)
        }
        tag("settings_use_custom_toggle").assertDoesNotExist()
        tag("settings_custom_strategies").assertDoesNotExist()
        verify(exactly = 4) { model.onSettingsChange(any()) }
    }

    @Test
    fun builtInListsCannotBeDeletedAndActiveScanLocksAllListEdits() {
        domains.value = listOf(
            DomainList("builtin", "Default", emptyList(), isBuiltIn = true),
            DomainList(
                "custom",
                "Custom",
                listOf("one.example", "two.example", "three.example", "four.example"),
                isActive = false,
            ),
        )
        render()
        click("domain_lists_btn")
        tag("domain_lists_sheet").assertIsDisplayed()
        tag("domain_list_delete_builtin").assertDoesNotExist()
        text(R.string.domain_list_sites_count, 0).assertIsDisplayed()
        text(R.string.domain_list_sites_count, 4).assertIsDisplayed()
        compose.onNodeWithText("one.example, two.example, three.example").assertIsDisplayed()
        checkbox("builtin").assertIsOn().performClick()
        checkbox("custom").assertIsOff().performClick()
        click("domain_list_delete_custom")
        text(R.string.domain_list_reset_defaults).performClick()
        verify(exactly = 1) { model.onToggleDomainList("builtin") }
        verify(exactly = 1) { model.onToggleDomainList("custom") }
        verify(exactly = 1) { model.onDeleteDomainList("custom") }
        verify(exactly = 1) { model.onResetDomainLists() }

        update { running.value = true }
        checkbox("builtin").assertIsNotEnabled()
        checkbox("custom").assertIsNotEnabled()
        tag("domain_list_delete_custom").assertIsNotEnabled()
        text(R.string.domain_list_reset_defaults).assertIsNotEnabled()
        click("domain_list_add_fab")
        tag("add_list_name").assertDoesNotExist()
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }
    }

    @Test
    fun domainListDialogRejectsMissingFieldsAndSubmitsOnlyTrimmedNonemptyLines() {
        render()
        click("domain_lists_btn")
        click("domain_list_add_fab")
        tag("add_list_sites").performTextReplacement("one.example")
        click("add_list_confirm")
        tag("add_list_name").performTextReplacement("  Sample  ")
        tag("add_list_sites").performTextReplacement("  \n   ")
        click("add_list_confirm")
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }
        tag("add_list_sites").performTextReplacement(" one.example \n\n two.example \n")
        click("add_list_confirm")
        tag("add_list_name").assertDoesNotExist()
        verify(exactly = 1) { model.onAddDomainList("Sample", listOf("one.example", "two.example")) }

        click("domain_list_add_fab")
        text(R.string.domain_list_cancel).performClick()
        tag("add_list_sites").assertDoesNotExist()
        verify(exactly = 1) { model.onAddDomainList(any(), any()) }
    }

    private fun checkbox(id: String) =
        compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag("domain_list_card_$id"))).performScrollTo()

    private fun assertFieldErrors(count: Int) {
        compose.onAllNodesWithText(label(R.string.strategy_settings_field_empty), useUnmergedTree = true)
            .assertCountEquals(count)
    }
}
