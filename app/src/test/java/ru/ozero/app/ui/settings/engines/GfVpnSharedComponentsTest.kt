package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnSharedComponentsTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun defaultListShowsMainAndUsesUpdatedSplitTunnelAction() {
        val actionVersion = mutableStateOf("first")
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                val version = actionVersion.value
                GfVpnSettingsContent(
                    advanced = false,
                    main = {
                        gfVpnMainScreen(
                            state = GfVpnMainState(
                                GfVpnOverviewLabels("Summary", "Available", null, "Split tunnel"),
                                true, "Countries", "Advanced",
                            ),
                            actions = GfVpnMainActions({ events += version }, {}),
                            modes = { Text("Modes") },
                            countries = { item { Text("Country option") } },
                        )
                    },
                    advancedContent = { item { Text("Advanced content") } },
                )
            }
        }
        rule.onNodeWithText("Summary").assertIsDisplayed()
        rule.onNodeWithText("Modes").assertIsDisplayed()
        rule.onNodeWithText("Countries").assertIsDisplayed()
        rule.onNodeWithText("Country option").assertIsDisplayed()
        rule.onNodeWithText("Advanced content").assertDoesNotExist()
        rule.runOnIdle { actionVersion.value = "updated" }
        rule.onNodeWithText("Split tunnel").performClick()
        rule.runOnIdle { assertEquals(listOf("updated"), events) }
    }

    @Test
    fun modeSectionsHonorTagsEnabledStateAndUpdatedCallback() {
        val selection = mutableStateOf("a")
        val enabled = mutableStateOf(true)
        val callbackVersion = mutableStateOf("first")
        val events = mutableListOf<String>()
        val modes = listOf("a" to "Alpha", "b" to "Beta", "c" to "Gamma")
        rule.setContent {
            OzeroTheme {
                val version = callbackVersion.value
                GfVpnSettingsContent(
                    advanced = false,
                    main = {
                        item { GfVpnSectionTitle("Custom title", Modifier.testTag("title")) }
                        item {
                            GfVpnModeSection(
                                "Tagged modes", selection.value, modes, "Hint", enabled.value,
                                {
                                    events += "$version:$it"
                                    selection.value = it
                                },
                                "mode-",
                            )
                        }
                        item {
                            GfVpnModeSection(
                                "Default section", "a", listOf("a" to "Default mode"), "Default hint", false, {},
                            )
                        }
                        item { GfVpnModeSelector("a", listOf("a" to "Direct mode"), false, {}) }
                    },
                    advancedContent = {},
                )
            }
        }
        rule.onNodeWithTag("title").assertIsDisplayed()
        rule.onNodeWithText("Hint").assertIsDisplayed()
        rule.onNodeWithTag("mode-a").assertIsSelected()
        rule.onNodeWithText("Default mode").assertIsSelected().assertIsNotEnabled()
        rule.onNodeWithText("Direct mode").assertIsSelected().assertIsNotEnabled()
        rule.runOnIdle { callbackVersion.value = "updated" }
        rule.onNodeWithTag("mode-c").performClick().assertIsSelected()
        rule.runOnIdle {
            assertEquals(listOf("updated:c"), events)
            enabled.value = false
        }
        rule.onNodeWithTag("mode-b").assertIsNotEnabled()
    }
}
