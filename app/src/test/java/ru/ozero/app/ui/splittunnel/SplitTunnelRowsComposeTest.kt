package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.SplitTunnelMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w420dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SplitTunnelRowsComposeTest {
    @get:Rule
    val rule = createComposeRule()

    private val first = AppRow("org.example.one", "Browser", isSystem = false, included = true)
    private val second = AppRow("org.example.two", "Browser", isSystem = true, included = false)
    private val rows = listOf(first, second)
    private val state = mutableStateOf(SplitTunnelUiState.Content(SplitTunnelMode.BLOCKLIST, "", rows, 1))
    private val toggles = mutableListOf<Pair<String, Boolean>>()
    private val loads = mutableListOf<String>()
    private var backCount = 0

    private fun routingLabel() = ApplicationProvider.getApplicationContext<Application>()
        .getString(R.string.split_tunnel_open_routing)

    private fun render() {
        rule.setContent {
            OzeroTheme {
                SplitTunnelScreenContent(
                    state = state.value,
                    onBack = { backCount++ },
                    onModeChange = { state.value = state.value.copy(mode = it) },
                    onToggleApp = { id, checked ->
                        toggles += id to checked
                        val updated = state.value.apps.map {
                            if (it.packageName == id) it.copy(included = checked) else it
                        }
                        state.value = state.value.copy(apps = updated, selectedCount = updated.count { it.included })
                    },
                    onQuery = { query ->
                        state.value = state.value.copy(query = query, apps = rows.filter { query in it.packageName })
                    },
                    iconLoader = { id ->
                        loads += id
                        if (id == second.packageName) ImageBitmap(4, 4) else null
                    },
                )
            }
        }
    }

    private fun checkbox(row: AppRow) = rule.onNode(
        isToggleable() and hasAnyAncestor(hasTestTag(SplitTunnelTestTags.APP_ROW_PREFIX + row.packageName)),
    )

    private fun mode(value: SplitTunnelMode) = rule.onNodeWithTag(SplitTunnelTestTags.MODE_SEGMENT_PREFIX + value.name)

    @Test
    fun routingActionTracksTheLatestAvailableCallback() {
        val action = mutableStateOf<(() -> Unit)?>(null)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                SplitTunnelScreenContent(
                    state = state.value,
                    onBack = {},
                    onModeChange = {},
                    onToggleApp = { _, _ -> },
                    onQuery = {},
                    onOpenRouting = action.value,
                )
            }
        }
        rule.onNodeWithText(routingLabel()).assertDoesNotExist()
        rule.runOnIdle { action.value = { events += "first" } }
        rule.onNodeWithText(routingLabel()).performClick()
        rule.runOnIdle { action.value = { events += "second" } }
        rule.onNodeWithText(routingLabel()).performClick()
        rule.runOnIdle { action.value = null }
        rule.onNodeWithText(routingLabel()).assertDoesNotExist()
        checkbox(first).assertIsOn()
        rule.runOnIdle { assertEquals(listOf("first", "second"), events) }
    }

    @Test
    fun loadingTransitionsToContentAndKeepsBackAvailable() {
        val current = mutableStateOf<SplitTunnelUiState>(SplitTunnelUiState.Loading)
        rule.setContent {
            OzeroTheme {
                SplitTunnelScreenContent(
                    state = current.value,
                    onBack = { backCount++ },
                    onModeChange = {},
                    onToggleApp = { _, _ -> },
                    onQuery = {},
                )
            }
        }
        rule.onNodeWithTag(SplitTunnelTestTags.LOADING).assertExists()
        rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertDoesNotExist()
        rule.onNodeWithTag(SplitTunnelTestTags.BACK).performClick()
        rule.runOnIdle { current.value = state.value }
        rule.onNodeWithTag(SplitTunnelTestTags.LOADING).assertDoesNotExist()
        checkbox(first).assertIsOn()
        rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertExists()
        rule.runOnIdle { assertEquals(1, backCount) }
    }

    @Test
    fun withoutAnIconProviderCheckboxUpdatesStayScopedToTheSelectedPackage() {
        rule.setContent {
            OzeroTheme {
                SplitTunnelScreenContent(
                    state = state.value,
                    onBack = { backCount++ },
                    onModeChange = {},
                    onToggleApp = { id, checked -> toggles += id to checked },
                    onQuery = {},
                )
            }
        }
        rule.onNodeWithText(routingLabel()).assertDoesNotExist()
        checkbox(second).performClick()
        rule.runOnIdle { state.value = state.value.copy(editable = false) }
        checkbox(second).assertIsNotEnabled()
        rule.onNodeWithTag(SplitTunnelTestTags.BACK).performClick()
        rule.runOnIdle {
            assertEquals(listOf(second.packageName to true), toggles)
            assertEquals(1, backCount)
        }
    }

    @Test
    fun lockedSelectionCannotBeClearedAndUnlockRestoresClearAction() {
        state.value = state.value.copy(editable = false)
        var clears = 0
        var routingOpens = 0
        rule.setContent {
            OzeroTheme {
                SplitTunnelScreenContent(
                    state = state.value,
                    onBack = {},
                    onModeChange = {},
                    onToggleApp = { _, _ -> },
                    onQuery = {},
                    onClearAll = { clears++ },
                    onOpenRouting = { routingOpens++ },
                )
            }
        }
        rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertIsNotEnabled()
        checkbox(first).assertIsOn().assertIsNotEnabled()
        rule.onNodeWithText(routingLabel()).performClick()
        rule.runOnIdle { assertEquals(1, routingOpens) }
        rule.runOnIdle { state.value = state.value.copy(editable = true) }
        rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).performClick()
        rule.runOnIdle { assertEquals(1, clears) }
    }

    @Test
    fun identicalLabelsKeepDistinctSelectionsAndLoadedIconsAfterReorder() {
        render()
        checkbox(first).assertIsOn().performClick()
        checkbox(first).assertIsOff()
        rule.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertDoesNotExist()
        rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertDoesNotExist()
        rule.runOnIdle { state.value = state.value.copy(apps = state.value.apps.reversed()) }
        checkbox(second).assertIsOff().performClick()
        checkbox(second).assertIsOn()
        checkbox(first).assertIsOff()
        rule.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertExists()
        rule.onAllNodesWithText("?").assertCountEquals(1)
        rule.runOnIdle {
            assertEquals(listOf(first.packageName to false, second.packageName to true), toggles)
            assertEquals(rows.map { it.packageName }, loads.sorted())
            state.value = state.value.copy(editable = false)
        }
        checkbox(second).assertIsOn().assertIsNotEnabled()
        checkbox(first).assertIsOff().assertIsNotEnabled()
        rule.onNodeWithTag(SplitTunnelTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(1, backCount) }
    }

    @Test
    fun filteringOutSelectedPackageRetainsCountAndRestoresRowsWhenCleared() {
        render()
        val search = rule.onNodeWithTag(SplitTunnelTestTags.SEARCH)
        search.performTextInput("two")
        checkbox(first).assertDoesNotExist()
        checkbox(second).assertIsOff()
        rule.onNodeWithTag(SplitTunnelTestTags.SELECTED_COUNT).assertExists()
        search.performTextInput("x")
        rule.onNodeWithTag(SplitTunnelTestTags.EMPTY).assertExists()
        rule.onNodeWithTag(SplitTunnelTestTags.APPS_LIST).assertDoesNotExist()
        rule.onNodeWithTag(SplitTunnelTestTags.CLEAR_ALL).assertExists()
        search.performTextClearance()
        rule.onNodeWithTag(SplitTunnelTestTags.EMPTY).assertDoesNotExist()
        checkbox(first).assertIsOn()
        checkbox(second).assertIsOff()
        rule.runOnIdle { assertEquals(emptyList<Pair<String, Boolean>>(), toggles) }
    }

    @Test
    fun legacyLanDescriptionCanTransitionToVisibleModesWithoutReloadingProvidedIcons() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val cached = first.copy(icon = ImageBitmap(4, 4))
        state.value = state.value.copy(mode = SplitTunnelMode.BYPASS_LAN, apps = listOf(cached))
        render()
        mode(SplitTunnelMode.BYPASS_LAN).assertDoesNotExist()
        rule.onNodeWithText(app.getString(R.string.split_tunnel_mode_bypass_lan_description)).assertExists()
        mode(SplitTunnelMode.ALL).performClick()
        mode(SplitTunnelMode.ALL).assertIsSelected()
        rule.onNodeWithText(app.getString(R.string.split_tunnel_mode_all_description)).assertExists()
        for (target in listOf(SplitTunnelMode.ALLOWLIST, SplitTunnelMode.BLOCKLIST)) {
            mode(target).performClick()
            mode(target).assertIsSelected()
            rule.onNodeWithTag(SplitTunnelTestTags.MODE_DESCRIPTION).assertDoesNotExist()
            checkbox(cached).assertIsOn()
            rule.onAllNodesWithText("?").assertCountEquals(0)
        }
        rule.runOnIdle { assertEquals(emptyList<String>(), loads) }
    }
}
