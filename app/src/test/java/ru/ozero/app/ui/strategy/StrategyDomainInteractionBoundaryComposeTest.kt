package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyDomainInteractionBoundaryComposeTest : StrategyScreenFixture() {
    @Test
    fun blankAndInvalidDraftsStayEditableUntilAValidListIsConfirmed() {
        render()
        click("domain_lists_btn")
        click("domain_list_add_fab")
        val name = tag("add_list_name")
        val sites = tag("add_list_sites")

        sites.performTextReplacement("one.example")
        click("add_list_confirm")
        name.assertIsDisplayed()
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }

        name.performTextReplacement("  Research  ")
        sites.performTextReplacement("  \n  ")
        click("add_list_confirm")
        sites.assertIsDisplayed()
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }

        val invalidDraft = "one.example\nnot a host"
        sites.performTextReplacement(invalidDraft)
        click("add_list_confirm")
        text(R.string.domain_list_invalid_domain).assertIsDisplayed()
        sites.assertTextContains(invalidDraft)
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }

        sites.performTextReplacement(" one.example \n\n two.example ")
        text(R.string.domain_list_invalid_domain).assertDoesNotExist()
        click("add_list_confirm")
        tag("add_list_name").assertDoesNotExist()
        verify(exactly = 1) { model.onAddDomainList("Research", listOf("one.example", "two.example")) }
    }

    @Test
    fun runningScanPreventsDomainMutationsAndModeChangesUntilItStops() {
        domains.value = listOf(
            DomainList("builtin", "Built in", listOf("one.example"), isBuiltIn = true),
            DomainList("custom", "Custom", listOf("two.example"), isBuiltIn = false),
        )
        render()
        click("domain_lists_btn")
        update { running.value = true }
        val checkbox = compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag("domain_list_card_builtin")))
        checkbox.assertIsNotEnabled()
        tag("domain_list_delete_custom").performScrollTo().assertIsNotEnabled()
        text(R.string.domain_list_reset_defaults).assertIsNotEnabled()
        click("domain_list_add_fab")
        tag("add_list_name").assertDoesNotExist()
        verify(exactly = 0) { model.onAddDomainList(any(), any()) }
        verify(exactly = 0) { model.onToggleDomainList(any()) }
        verify(exactly = 0) { model.onDeleteDomainList(any()) }
        verify(exactly = 0) { model.onResetDomainLists() }

        update { running.value = false }
        checkbox.performScrollTo().performClick()
        verify(exactly = 1) { model.onToggleDomainList("builtin") }
        tag("domain_list_delete_custom").performScrollTo().performClick()
        verify(exactly = 1) { model.onDeleteDomainList("custom") }
        text(R.string.domain_list_reset_defaults).performClick()
        verify(exactly = 1) { model.onResetDomainLists() }
    }

    @Test
    fun runningModeSelectionIsIgnoredAndWorksAfterStopping() {
        render()
        update { running.value = true }
        click("scan_mode_deep")
        verify(exactly = 0) { model.onSettingsChange(any()) }
        update { running.value = false }
        click("scan_mode_deep")
        verify(exactly = 1) { model.onSettingsChange(match { it.evolutionMode }) }
    }
}
