package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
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
class WarpProfileFooterComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun footerSurvivesListModeAndSelectionTracksReorderedProfiles() {
        val lazy = mutableStateOf(false)
        val profiles = mutableStateOf(
            listOf(
                WarpProfilePresentation("one", "First", "one.example:443", false),
                WarpProfilePresentation("two", "Second", "two.example:443", false),
            ),
        )
        val selected = mutableListOf<String>()
        compose.setContent {
            OzeroTheme {
                WarpProfileListContent(
                    profiles = profiles.value,
                    callbacks = WarpProfileCallbacks(
                        onSelect = { selected += it },
                        onEdit = {},
                        onDelete = {},
                    ),
                    lazy = lazy.value,
                    footer = { Text("Add profile") },
                )
            }
        }
        compose.onNodeWithText("Add profile").assertIsDisplayed()
        compose.onNodeWithText("First").performClick()
        compose.runOnIdle {
            profiles.value = profiles.value.reversed()
            lazy.value = true
        }
        compose.onNodeWithText("Add profile").assertIsDisplayed()
        compose.onNodeWithText("Second").performClick()
        assertEquals(listOf("one", "two"), selected)
    }
}
