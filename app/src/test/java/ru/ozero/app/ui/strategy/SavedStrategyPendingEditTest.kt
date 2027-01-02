package ru.ozero.app.ui.strategy

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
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
class SavedStrategyPendingEditTest : StrategyScreenFixture() {
    @Test
    fun failedPendingEditRetainsDraftAcrossAccessChangeAndRetryTargetsUpdatedCard() {
        val items = mutableStateOf(listOf(SavedStrategy("one", "original", "Original")))
        val editable = mutableStateOf(true)
        val events = mutableListOf<String>()
        var receipt: ((Boolean) -> Unit)? = null
        compose.setContent {
            OzeroTheme {
                SharedSavedStrategiesSheet(
                    onDismiss = {}, labels = labels, strategies = items.value, usageHistory = null,
                    currentNetworkId = null, editable = editable.value,
                    onApply = {}, onDelete = {},
                    onPin = { id, pinned ->
                        events += "pin:$id:$pinned"
                        items.value = items.value.map { if (it.id == id) it.copy(isPinned = pinned) else it }
                    },
                    onEdit = { edit, done ->
                        events += "edit:${edit.id}:${edit.name}:${edit.command}"
                        receipt = done
                    },
                    onAddManual = { _, _, done -> done(SavedStrategyAddResult.SAVED) },
                )
            }
        }
        click("saved_edit_one")
        tag("saved_strategy_name").performTextReplacement("Draft")
        tag("saved_strategy_command").performTextReplacement("updated")
        click("saved_strategy_confirm")
        tag("saved_strategy_name").assertIsNotEnabled()
        tag("saved_strategy_confirm").assertIsNotEnabled()
        update {
            editable.value = false
            receipt!!(false)
        }
        tag("saved_strategy_name").assertTextContains("Draft")
        tag("saved_strategy_command").assertTextContains("updated")
        tag("saved_strategy_confirm").assertIsNotEnabled()
        update { editable.value = true }
        click("saved_strategy_confirm")
        update {
            items.value = listOf(SavedStrategy("one", "updated", "Draft"))
            receipt!!(true)
        }
        tag("saved_strategy_confirm").assertDoesNotExist()
        click("saved_pin_one")
        click("saved_pin_one")
        assertEquals(
            listOf("edit:one:Draft:updated", "edit:one:Draft:updated", "pin:one:true", "pin:one:false"),
            events,
        )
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
