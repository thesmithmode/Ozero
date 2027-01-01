package ru.ozero.app.ui.strategy

import ru.ozero.app.ui.strategy.SavedStrategyEditIntent as EditIntent
import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.pressBack
import io.mockk.every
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
class SavedStrategyEditorReceiptComposeTest : StrategyScreenFixture() {
    private val receipts = mutableListOf<(Boolean) -> Unit>()

    private fun openLibrary() {
        saved.value = listOf(SavedStrategy("fixture", "previous local text", name = "Previous title"))
        render()
        every { model.onEdit(any<SavedStrategyEdit>(), any()) } answers { receipts += lastArg<(Boolean) -> Unit>() }
        every { model.onAddManual(any(), any(), any()) } answers {
            val callback = lastArg<(SavedStrategyAddResult) -> Unit>()
            receipts += { callback(if (it) SavedStrategyAddResult.SAVED else SavedStrategyAddResult.FAILED) }
        }
        click("saved_strategies_btn")
    }

    private fun enterDraft(name: String, command: String) {
        tag("saved_strategy_name").performTextReplacement(name)
        tag("saved_strategy_command").performTextReplacement(command)
        click("saved_strategy_confirm")
    }

    private fun retryFailure(open: String) {
        openLibrary()
        click(open)
        enterDraft("Draft title", "local draft text")
        assertEquals(1, receipts.size)
        tag("saved_strategy_confirm").assertIsNotEnabled()
        update { receipts[0](false) }
        text(R.string.desktop_pref_byedpi_save).assertDoesNotExist()
        tag("saved_strategy_name").assertTextContains("Draft title")
        tag("saved_strategy_command").assertTextContains("local draft text")
        tag("saved_strategy_confirm").assertIsEnabled()
        click("saved_strategy_confirm")
        assertEquals(2, receipts.size)
        update { receipts[1](true) }
        tag("saved_strategy_confirm").assertDoesNotExist()
    }

    @Test
    fun failedManualAddRetainsDraftAndRetriesWithOwnedReceipt() = retryFailure("add_manual_button")

    @Test
    fun failedManualEditRetainsDraftAndRetriesWithOwnedReceipt() = retryFailure("saved_edit_fixture")

    @Test
    fun failedNameOnlyEditRetainsDraftAndRetriesNameOnly() {
        openLibrary()
        click("saved_edit_fixture")
        tag("saved_strategy_name").performTextReplacement("New title")
        click("saved_strategy_confirm")
        tag("saved_strategy_confirm").assertIsNotEnabled()
        update { receipts.single()(false) }
        tag("saved_strategy_name").assertTextContains("New title")
        tag("saved_strategy_command").assertTextContains("previous local text")
        tag("saved_strategy_confirm").assertIsEnabled()
        click("saved_strategy_confirm")
        assertEquals(2, receipts.size)
        update { receipts.last()(true) }
        tag("saved_strategy_confirm").assertDoesNotExist()
        verify(exactly = 2) {
            model.onEdit(SavedStrategyEdit("fixture", "New title", "previous local text", EditIntent.NAME_ONLY), any())
        }
        verify(exactly = 0) { model.onEdit(match { it.intent != EditIntent.NAME_ONLY }, any()) }
    }

    @Test
    fun failedCommandOnlyEditRetainsDraftAndRetriesCommandOnly() {
        openLibrary()
        click("saved_edit_fixture")
        tag("saved_strategy_command").performTextReplacement("Updated local text")
        click("saved_strategy_confirm")
        tag("saved_strategy_confirm").assertIsNotEnabled()
        update { receipts.single()(false) }
        tag("saved_strategy_name").assertTextContains("Previous title")
        tag("saved_strategy_command").assertTextContains("Updated local text")
        tag("saved_strategy_confirm").assertIsEnabled()
        click("saved_strategy_confirm")
        assertEquals(2, receipts.size)
        update { receipts.last()(true) }
        tag("saved_strategy_confirm").assertDoesNotExist()
        verify(exactly = 2) {
            model.onEdit(
                SavedStrategyEdit("fixture", "Previous title", "Updated local text", EditIntent.COMMAND_ONLY), any(),
            )
        }
        verify(exactly = 0) { model.onEdit(match { it.intent != EditIntent.COMMAND_ONLY }, any()) }
    }

    @Test
    fun unchangedEditUsesReadOnlyConfirmationAndRetriesRefusedReceipt() {
        openLibrary()
        click("saved_edit_fixture")
        click("saved_strategy_confirm")
        assertEquals(1, receipts.size)
        update { receipts.single()(false) }
        tag("saved_strategy_name").assertTextContains("Previous title")
        tag("saved_strategy_command").assertTextContains("previous local text")
        tag("saved_strategy_confirm").assertIsEnabled()
        click("saved_strategy_confirm")
        assertEquals(2, receipts.size)
        update { receipts.last()(true) }
        tag("saved_strategy_confirm").assertDoesNotExist()
        verify(exactly = 2) {
            model.onEdit(
                SavedStrategyEdit("fixture", "Previous title", "previous local text", EditIntent.UNCHANGED), any(),
            )
        }
        verify(exactly = 0) { model.onEdit(match { it.intent != EditIntent.UNCHANGED }, any()) }
    }

    @Test
    fun pendingManualAddCannotBeDismissedOrEdited() = pendingDialogCannotBeDismissedOrEdited("add_manual_button")

    @Test
    fun pendingManualEditCannotBeDismissedOrEdited() = pendingDialogCannotBeDismissedOrEdited("saved_edit_fixture")

    private fun pendingDialogCannotBeDismissedOrEdited(open: String) {
        openLibrary()
        click(open)
        enterDraft("Draft title", "local draft text")
        tag("saved_strategy_confirm").assertIsNotEnabled()
        tag("saved_strategy_name").assertIsNotEnabled()
        tag("saved_strategy_command").assertIsNotEnabled()
        text(R.string.saved_strategy_cancel).assertIsNotEnabled()
        pressBack()
        tag("saved_strategy_command").assertTextContains("local draft text")
        update { receipts[0](false) }
        text(R.string.desktop_pref_byedpi_save).assertDoesNotExist()
        text(R.string.saved_strategy_cancel).assertIsEnabled().performClick()
        tag("saved_strategy_confirm").assertDoesNotExist()
    }
}
