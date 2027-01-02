package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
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
class SavedStrategySheetActionsTest : StrategyScreenFixture() {
    private val items = mutableStateOf(listOf(SavedStrategy("one", "original", "Original")))
    private val failure = mutableStateOf<String?>(null)
    private val events = mutableListOf<String>()

    private fun openSheet() {
        compose.setContent {
            OzeroTheme {
                SharedSavedStrategiesSheet(
                    onDismiss = {}, labels = labels, strategies = items.value, usageHistory = null,
                    currentNetworkId = null, onApply = { events += "apply:$it" },
                    onDelete = {
                        events += "delete:$it"
                        failure.value = "Delete failed"
                    },
                    onPin = { id, pinned -> events += "pin:$id:$pinned" },
                    onEdit = { edit, receipt ->
                        events += "edit:${edit.id}:${edit.name}:${edit.command}"
                        failure.value = "Edit failed"
                        receipt(false)
                    },
                    onAddManual = { name, command, receipt ->
                        events += "add:$name:$command"
                        failure.value = "Add failed"
                        receipt(SavedStrategyAddResult.FAILED)
                    },
                    actionError = failure.value,
                )
            }
        }
    }

    @Test
    fun failedAddShowsErrorInsideEditorAndKeepsDraft() {
        openSheet()
        click("add_manual_button")
        tag("saved_strategy_name").performTextReplacement("Draft")
        tag("saved_strategy_command").performTextReplacement("candidate")
        click("saved_strategy_confirm")
        compose.onNodeWithText("Add failed").assertIsDisplayed()
        tag("saved_strategy_name").assertTextContains("Draft")
        tag("saved_strategy_command").assertTextContains("candidate")
        tag("saved_strategy_confirm").assertIsEnabled()
        assertEquals(listOf("add:Draft:candidate"), events)
    }

    @Test
    fun failedRenameShowsErrorAndPreservesOriginalCardAfterCancel() {
        openSheet()
        click("saved_edit_one")
        tag("saved_strategy_name").performTextReplacement("Renamed")
        click("saved_strategy_confirm")
        compose.onNodeWithText("Edit failed").assertIsDisplayed()
        tag("saved_strategy_name").assertTextContains("Renamed")
        tag("saved_strategy_confirm").assertIsEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Original").assertIsDisplayed()
        compose.onNodeWithText("Edit failed").assertIsDisplayed()
        assertEquals(listOf("edit:one:Renamed:original"), events)
    }

    @Test
    fun failedDeleteKeepsItemAndUpdatedListActionsTargetCurrentValues() {
        openSheet()
        click("saved_delete_one")
        compose.onNodeWithText("Delete failed").assertIsDisplayed()
        tag("saved_item_one").assertIsDisplayed()
        update {
            items.value = listOf(SavedStrategy("two", "replacement", "Replacement", isPinned = true))
            failure.value = null
        }
        tag("saved_item_one").assertDoesNotExist()
        compose.onNodeWithText("Delete failed").assertDoesNotExist()
        click("saved_apply_two")
        click("saved_pin_two")
        click("saved_delete_two")
        tag("saved_item_two").assertIsDisplayed()
        compose.onNodeWithText("Delete failed").assertIsDisplayed()
        assertEquals(listOf("delete:one", "apply:replacement", "pin:two:false", "delete:two"), events)
    }

    private val labels = StrategySavedLabels(
        savedTitle = "Saved", addButton = "Add", empty = "Empty", historyTitle = "History",
        historyEmpty = "Empty history", commandEmpty = "Required", addTitle = "Add strategy", editTitle = "Edit",
        renameHint = "Name", commandHint = "Command", save = "Save", cancel = "Cancel", pin = "Pin",
        unpin = "Unpin", apply = "Apply", delete = "Delete", unverified = "Unverified",
        stale = { "Stale $it" }, fresh = { "Fresh $it" }, bestOnNetwork = "Current", bestOtherNetwork = "Other",
        justNow = "Now", minutesAgo = { "$it minutes" }, hoursAgo = { "$it hours" }, daysAgo = { "$it days" },
    )
}
