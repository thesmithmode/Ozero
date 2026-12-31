package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.SavedStrategy
import ru.ozero.app.ui.strategy.SavedStrategyAddResult
import ru.ozero.app.ui.strategy.SharedSavedStrategiesSheet
import ru.ozero.app.ui.strategy.StrategySavedLabels
import ru.ozero.app.ui.strategy.UsageEntry

@OptIn(ExperimentalTestApi::class)
class SharedSavedStrategiesTest {
    @Test
    fun `saved and history actions forward the selected command`() = runComposeUiTest {
        var applied = ""
        var pin = ""
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                SharedSavedStrategiesSheet(
                    onDismiss = {},
                    strategies = listOf(SavedStrategy("one", "saved command")),
                    usageHistory = listOf(UsageEntry("history command")), currentNetworkId = "",
                    labels = labels, onApply = { applied = it }, onPin = { id, _ -> pin = id },
                    onDelete = {},
                    onEdit = { _, _, _, receipt -> receipt(true) },
                    onAddManual = { _, _, receipt -> receipt(SavedStrategyAddResult.SAVED) },
                )
            }
        }
        onNodeWithTag("saved_apply_one").performClick()
        runOnIdle { assertEquals("saved command", applied) }
        onNodeWithTag("saved_pin_one").performClick()
        runOnIdle { assertEquals("one", pin) }
        onNodeWithTag("history_apply_0").performScrollTo().performClick()
        runOnIdle { assertEquals("history command", applied) }
    }

    private val labels = StrategySavedLabels(
        savedTitle = "Saved", addButton = "Add", empty = "Empty", historyTitle = "History",
        historyEmpty = "Empty history",
        commandEmpty = "Required", addTitle = "Add", editTitle = "Edit", renameHint = "Name", commandHint = "Command",
        save = "Save", cancel = "Cancel", pin = "Pin", unpin = "Unpin", apply = "Apply", delete = "Delete",
        unverified = "Unverified", stale = { "Stale $it" }, fresh = { "Fresh $it" },
        bestOnNetwork = "Current", bestOtherNetwork = "Other", justNow = "Now",
        minutesAgo = { "$it minutes" }, hoursAgo = { "$it hours" }, daysAgo = { "$it days" },
    )
}
