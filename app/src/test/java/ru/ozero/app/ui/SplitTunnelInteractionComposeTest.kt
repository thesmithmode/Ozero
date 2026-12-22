package ru.ozero.app.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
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
import ru.ozero.app.ui.splittunnel.AppRow
import ru.ozero.app.ui.splittunnel.SplitTunnelScreenContent
import ru.ozero.app.ui.splittunnel.SplitTunnelTestTags
import ru.ozero.app.ui.splittunnel.SplitTunnelUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SplitTunnelMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1100dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplitTunnelInteractionComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val state = mutableStateOf(
        SplitTunnelUiState.Content(
            mode = SplitTunnelMode.ALLOWLIST,
            query = "",
            apps = listOf(AppRow("example.app", "Example", false, false)),
        ),
    )
    private val events = mutableListOf<String>()

    private fun render() {
        compose.setContent {
            OzeroTheme {
                SplitTunnelScreenContent(
                    state = state.value,
                    onBack = { events += "back" },
                    onModeChange = { events += "mode:$it" },
                    onToggleApp = { name, checked -> events += "$name:$checked" },
                    onQuery = { events += "query:$it" },
                    onClearAll = { events += "clear" },
                    onOpenRouting = { events += "routing" },
                )
            }
        }
    }

    private fun checkbox() = compose.onNode(
        isToggleable() and hasAnyAncestor(hasTestTag(SplitTunnelTestTags.APP_ROW_PREFIX + "example.app")),
        useUnmergedTree = true,
    )

    @Test
    fun clearingSelectionRemovesTheClearActionAndCount() {
        render()
        checkbox().assertIsOff().performClick()
        compose.runOnIdle {
            assertEquals(listOf("example.app:true"), events)
            state.value = state.value.copy(
                apps = state.value.apps.map { it.copy(included = true) },
                selectedCount = 1,
            )
        }
        checkbox().assertIsOn()
        compose.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertExists()
        compose.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).performClick()
        compose.runOnIdle {
            assertEquals(listOf("example.app:true", "clear"), events)
            state.value = state.value.copy(
                apps = state.value.apps.map { it.copy(included = false) },
                selectedCount = 0,
            )
        }
        checkbox().assertIsOff()
        compose.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertDoesNotExist()
        compose.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertDoesNotExist()
    }

    @Test
    fun lockedConfigurationDisablesChangesButAllowsBack() {
        state.value = state.value.copy(editable = false)
        render()
        compose.onNodeWithTag(SplitTunnelTestTags.DISABLED_BANNER).assertExists()
        checkbox().assertIsNotEnabled()
        compose.onNodeWithTag(SplitTunnelTestTags.SEARCH).assertIsNotEnabled()
        compose.onNodeWithTag(SplitTunnelTestTags.MODE_SEGMENT_PREFIX + SplitTunnelMode.ALL.name)
            .assertIsNotEnabled()
        compose.onNodeWithTag(SplitTunnelTestTags.BACK).performClick()
        compose.runOnIdle { assertEquals(listOf("back"), events) }
    }

    @Test
    fun lockedConfigurationStillOpensRoutingForInspection() {
        state.value = state.value.copy(editable = false)
        render()
        compose.onNodeWithText("Правила маршрутизации и DNS").performClick()
        compose.runOnIdle { assertEquals(listOf("routing"), events) }
        checkbox().assertIsNotEnabled()
    }
}
