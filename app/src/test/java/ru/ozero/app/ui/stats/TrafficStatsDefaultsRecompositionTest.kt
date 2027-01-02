package ru.ozero.app.ui.stats

import android.app.Application
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsDefaultsRecompositionTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun explicitHistoryKeyKeepsConfirmationAcrossPeriodChangesAndResetsWhenKeyChanges() {
        val period = mutableStateOf(TrafficTimeframe.DAY)
        val key = mutableStateOf("first")
        val clears = mutableListOf<TrafficTimeframe>()
        val labels = TrafficStatsLabels(
            title = "History", backDescription = "Back", clearFilter = "Reset", allEngines = "All",
            sessions = "Sessions", clearDescription = "Clear", clearTitle = "Clear history?",
            clearMessage = "Remove completed sessions", clearConfirm = "Remove", clearCancel = "Cancel",
            sortDescription = "Sort", deleteDescription = "Delete",
        )
        val snackbar = SnackbarHostState()
        composeRule.setContent {
            OzeroTheme {
                SharedTrafficStatsScreen(
                    onBack = {}, snackbarHostState = snackbar,
                    filters = TrafficStatsFilters(
                        periodLabels = mapOf(TrafficTimeframe.DAY to "Day", TrafficTimeframe.ALL to "All time"),
                        period = period.value, onPeriod = { period.value = it },
                        engines = emptyList(), selectedEngines = emptySet(), onEngine = {}, onClearEngines = {},
                    ),
                    overview = TrafficStatsOverview(
                        received = "0 B", sent = "0 B", sessionCountText = "1 session",
                        chart = null, engineSummaries = emptyList(),
                    ),
                    history = TrafficStatsHistory(
                        sessions = listOf(TrafficStatsSessionItem("one", "09:00", "1 KB")),
                        expanded = true, onToggle = {}, sortLabels = mapOf("time" to "Newest"),
                        sort = "time", onSort = {}, onClear = { clears += period.value }, onDelete = {},
                    ),
                    colorForEngine = { Color.Cyan }, labels = labels, historyKey = key.value,
                )
            }
        }
        composeRule.onNodeWithTag("clear_sessions").performClick()
        composeRule.runOnIdle { period.value = TrafficTimeframe.ALL }
        composeRule.onNodeWithText("Clear history?").assertIsDisplayed()
        composeRule.runOnIdle { key.value = "second" }
        composeRule.onNodeWithText("Clear history?").assertDoesNotExist()
        composeRule.onNodeWithTag("clear_sessions").performClick()
        composeRule.onNodeWithText("Remove").performClick()
        composeRule.runOnIdle { assertEquals(listOf(TrafficTimeframe.ALL), clears) }
    }

    @Test
    fun defaultListKeepsScrollPositionAcrossRecomposition() {
        val changed = mutableStateOf(false)
        composeRule.setContent {
            OzeroTheme {
                if (changed.value) Text("Updated")
                TrafficStatsList {
                    items(40) { Text("Default $it", Modifier.height(60.dp)) }
                }
            }
        }
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        composeRule.runOnIdle { changed.value = true }
        composeRule.onNodeWithText("Default 20").assertIsDisplayed()
    }

    @Test
    fun explicitListKeepsScrollPositionAcrossRecomposition() {
        val explicitState = LazyListState()
        val changed = mutableStateOf(true)
        composeRule.setContent {
            OzeroTheme {
                if (changed.value) Text("Updated explicit")
                TrafficStatsList(modifier = Modifier.testTag("explicit"), state = explicitState) {
                    items(40) { Text("Explicit $it", Modifier.height(60.dp)) }
                }
            }
        }
        composeRule.onNodeWithTag("explicit").performScrollToIndex(15)
        composeRule.runOnIdle { changed.value = false }
        composeRule.onNodeWithText("Explicit 15").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(15, explicitState.firstVisibleItemIndex) }
    }
}
