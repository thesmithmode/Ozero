package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels
import ru.ozero.shared.routingui.SplitTunnelPresentation

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplitTunnelDefaultActionsComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun defaultClearActionKeepsSelectionUntilExplicitActionHandlesIt() {
        val explicit = mutableStateOf(false)
        val state = mutableStateOf(
            SplitTunnelUiState.Content(
                SplitTunnelMode.ALLOWLIST, "", listOf(AppRow("org.example.app", "App", false, true)), 1,
            ),
        )
        var clears = 0
        compose.setContent {
            OzeroTheme {
                if (explicit.value) {
                    SplitTunnelScreenContent(state.value, {}, {}, { _, _ -> }, {}, onClearAll = {
                        clears++
                        state.value = state.value.copy(selectedCount = 0, apps = emptyList())
                    })
                } else {
                    SplitTunnelScreenContent(state.value, {}, {}, { _, _ -> }, {})
                }
            }
        }
        compose.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).performClick()
        compose.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertExists()
        compose.onNodeWithText("App").assertExists()
        compose.runOnIdle { explicit.value = true }
        compose.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).performClick()
        compose.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertDoesNotExist()
        compose.onNodeWithText("App").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, clears) }
    }

    @Test
    fun sharedClearActionDefaultsToNoOpAndExplicitModifierAndCallbackWork() {
        val explicit = mutableStateOf(false)
        val count = mutableStateOf(1)
        val labels = SplitTunnelContentLabels(
            "Search", "No apps", "System", "Disabled", "Unavailable", "Selected", "Available", "Unavailable mode",
        )
        var clears = 0
        compose.setContent {
            OzeroTheme {
                if (explicit.value) {
                    SplitTunnelContent(
                        listOf(RoutingModeOption("all", "All", "")), "all", "", emptyList(),
                        count.value, true, labels, {}, {}, { _, _ -> },
                        onClearAll = {
                            clears++
                            count.value = 0
                        },
                        presentation = SplitTunnelPresentation(showClearAll = true, clearAllLabel = "Clear"),
                        modifier = Modifier.testTag("custom-content"),
                    )
                } else {
                    SplitTunnelContent(
                        listOf(RoutingModeOption("all", "All", "")), "all", "", emptyList(),
                        count.value, true, labels, {}, {}, { _, _ -> },
                        presentation = SplitTunnelPresentation(showClearAll = true, clearAllLabel = "Clear"),
                    )
                }
            }
        }
        compose.onNodeWithText("Clear").performClick().assertExists()
        compose.runOnIdle { explicit.value = true }
        compose.onNodeWithTag("custom-content").assertExists()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("Clear").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, clears) }
    }
}
