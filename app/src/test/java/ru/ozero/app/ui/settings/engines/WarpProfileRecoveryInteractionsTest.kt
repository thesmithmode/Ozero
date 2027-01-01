package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpProfileRecoveryInteractionsTest {
    @get:Rule val rule = createComposeRule()

    private val first = WarpProfilePresentation("first", "First", "first.example:443", true)
    private val second = WarpProfilePresentation("second", "Second", "second.example:443", false)
    private val labels = WarpProfileScreenLabels(
        "WARP", "Back", "Info", "Empty", "Generate", "Import", "Registering", "Cancel", null, "Edit",
    )

    @Test
    fun reorderedProfilesKeepActionsBoundToTheirIds() {
        val profiles = mutableStateOf(listOf(first, second))
        val events = mutableListOf<String>()
        val callbacks = WarpProfileCallbacks(
            { events += "select:$it" }, { events += "edit:$it" }, { events += "delete:$it" },
        )
        rule.setContent {
            OzeroTheme { WarpProfileListContent(profiles.value, callbacks, lazy = true) }
        }
        rule.runOnIdle { profiles.value = listOf(second, first) }
        rule.onNodeWithText("Second").performSemanticsAction(SemanticsActions.OnClick)
        val actions = rule.onAllNodes(hasAnyAncestor(hasText("Second")) and hasClickAction())
        actions.assertCountEquals(2)
        actions[0].performClick()
        actions[1].performClick()
        rule.runOnIdle { assertEquals(listOf("select:second", "edit:second", "delete:second"), events) }
    }

    @Test
    fun profileActionsBecomeAvailableAfterManagementRecovers() {
        val enabled = mutableStateOf(false)
        val events = mutableListOf<String>()
        val callbacks = WarpProfileCallbacks({}, { events += it }, {})
        rule.setContent {
            OzeroTheme { WarpProfileListContent(listOf(first), callbacks, enabled = enabled.value, editLabel = "Edit") }
        }
        val actions = rule.onAllNodes(hasAnyAncestor(hasText("First")) and hasClickAction())
        actions.assertCountEquals(2)
        actions[0].assertIsNotEnabled()
        actions[1].assertIsNotEnabled()
        rule.runOnIdle { enabled.value = true }
        actions[0].performClick()
        rule.runOnIdle { assertEquals(listOf("first"), events) }
    }

    @Test
    fun errorMovesBetweenEmptyAndPopulatedScreenAndClearsOnRecovery() {
        val profiles = mutableStateOf(emptyList<WarpProfilePresentation>())
        val error = mutableStateOf<String?>("Import failed")
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                WarpProfileScreen(
                    WarpProfileState(
                        labels = labels,
                        profiles = profiles.value,
                        callbacks = WarpProfileCallbacks({}, { events += it }, {}),
                        error = error.value,
                        registering = false,
                        progressText = null,
                        progressCurrent = 0,
                        progressTotal = 0,
                        onBack = {},
                        info = WarpInfoLabels("Details", "Intro", "Close"),
                        onLinkClick = {},
                        onGenerate = {},
                        onCancelGenerate = {},
                        onImport = {},
                    ),
                )
            }
        }
        rule.onNodeWithText("Import failed").assertIsDisplayed()
        rule.runOnIdle { profiles.value = listOf(first) }
        rule.onNodeWithText("Import failed").assertIsDisplayed()
        rule.onNodeWithText("First").assertIsDisplayed()
        rule.runOnIdle { error.value = null }
        rule.onNodeWithText("Import failed").assertDoesNotExist()
        val actions = rule.onAllNodes(hasAnyAncestor(hasText("First")) and hasClickAction())
        actions.assertCountEquals(2)
        actions[0].performClick()
        rule.runOnIdle { assertEquals(listOf("first"), events) }
        rule.runOnIdle { profiles.value = emptyList() }
        rule.onNodeWithText("First").assertDoesNotExist()
        rule.onNodeWithText("Empty").assertIsDisplayed()
    }
}
