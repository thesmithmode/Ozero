package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedLocationAndProfileListComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun `lazy profile list displays error and forwards selection edit and delete to the correct profile`() {
        val profiles = mutableStateOf(emptyList<WarpProfilePresentation>())
        val selected = mutableStateOf(false)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                WarpProfileListContent(
                    profiles = profiles.value.map { it.copy(selected = selected.value) },
                    callbacks = WarpProfileCallbacks(
                        onSelect = {
                            events += "select:$it"
                            selected.value = true
                        },
                        onEdit = { events += "edit:$it" },
                        onDelete = { events += "delete:$it" },
                    ),
                    role = Role.RadioButton,
                    editLabel = "Edit profile",
                    deleteLabel = "Delete profile",
                    error = "Unable to load profiles",
                    lazy = true,
                )
            }
        }
        rule.onNodeWithText("Unable to load profiles").assertIsDisplayed()
        rule.onAllNodesWithText("Primary").assertCountEquals(0)
        rule.runOnIdle {
            profiles.value = listOf(WarpProfilePresentation("p1", "Primary", "192.0.2.1:2408", false, "Active details"))
        }
        rule.onNodeWithText("Primary").assertIsNotSelected().performClick().assertIsSelected()
        rule.onNodeWithText("Active details").assertIsDisplayed()
        rule.onNodeWithContentDescription("Edit profile").performClick()
        rule.onNodeWithContentDescription("Delete profile: Primary").performClick()
        assertEquals(listOf("select:p1", "edit:p1", "delete:p1"), events)
    }

    @Test
    fun `nonlazy disabled profile exposes no enabled actions`() {
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                WarpProfileListContent(
                    profiles = listOf(WarpProfilePresentation("p2", "Unavailable", "192.0.2.2:2408", true)),
                    callbacks = WarpProfileCallbacks(
                        onSelect = { events += "select:$it" },
                        onEdit = { events += "edit:$it" },
                        onDelete = { events += "delete:$it" },
                    ),
                    enabled = false,
                    editLabel = "Edit unavailable",
                    deleteLabel = "Delete unavailable",
                )
            }
        }
        rule.onNodeWithText("Unavailable").assertIsSelected().assertIsNotEnabled()
        rule.onNodeWithContentDescription("Edit unavailable").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Delete unavailable: Unavailable").assertIsNotEnabled()
        assertEquals(emptyList<String>(), events)
    }
}
