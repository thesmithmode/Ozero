package ru.ozero.app.ui.settings

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedAutoModeEdgeComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun saveErrorAppearsChangesAndClearsWithoutRemovingPriority() {
        val error = mutableStateOf<String?>(null)
        composeRule.setContent {
            OzeroTheme {
                SharedAutoModeScreen(
                    title = "Automatic", backDescription = "Back", onBack = {},
                    priority = listOf(EngineId.WARP), onMove = { _, _ -> }, warning = null,
                    summary = "Priority", up = "Up", down = "Down", saveError = error.value,
                )
            }
        }
        composeRule.onNodeWithText("Save failed").assertDoesNotExist()
        composeRule.runOnIdle { error.value = "Save failed" }
        composeRule.onNodeWithText("Save failed").assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + EngineId.WARP.name)
            .assertIsDisplayed()
        composeRule.runOnIdle { error.value = "Still unavailable" }
        composeRule.onNodeWithText("Still unavailable").assertIsDisplayed()
        composeRule.onNodeWithText("Save failed").assertDoesNotExist()
        composeRule.runOnIdle { error.value = null }
        composeRule.onNodeWithText("Still unavailable").assertDoesNotExist()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + EngineId.WARP.name)
            .assertIsDisplayed()
    }

    @Test
    fun emptyPriorityShowsSummaryAndBackRemainsAvailable() {
        var backCount = 0
        val priority = mutableStateOf<List<EngineId>?>(null)
        composeRule.setContent {
            OzeroTheme {
                SharedAutoModeScreen(
                    title = "Automatic", backDescription = "Back", onBack = { backCount++ },
                    priority = priority.value, onMove = { _, _ -> }, warning = null,
                    summary = "Priority", up = "Up", down = "Down",
                )
            }
        }
        composeRule.onNodeWithText("Priority").assertDoesNotExist()
        composeRule.runOnIdle { priority.value = emptyList() }
        composeRule.onNodeWithText("Priority").assertIsDisplayed()
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_ITEM_PREFIX + EngineId.WARP.name)
            .assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backCount)
        composeRule.onNodeWithTag(SettingsTestTags.AUTO_MODE_SCREEN).assertIsDisplayed()
    }
}
