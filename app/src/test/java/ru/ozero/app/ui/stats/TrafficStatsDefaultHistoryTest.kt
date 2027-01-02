package ru.ozero.app.ui.stats

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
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
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h850dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsDefaultHistoryTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun changingPeriodDismissesPendingClearForDefaultHistoryKey() {
        val period = mutableStateOf(TrafficTimeframe.DAY)
        val clears = mutableListOf<TrafficTimeframe>()
        val snackbar = SnackbarHostState()
        val labels = TrafficStatsLabels(
            title = "History", backDescription = "Back", clearFilter = "Reset", allEngines = "All",
            sessions = "Sessions", clearDescription = "Clear", clearTitle = "Clear history?",
            clearMessage = "Remove completed sessions", clearConfirm = "Remove", clearCancel = "Cancel",
            sortDescription = "Sort", deleteDescription = "Delete",
        )
        rule.setContent {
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
                    colorForEngine = { Color.Cyan }, labels = labels,
                )
            }
        }
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.onNodeWithText("Clear history?").assertIsDisplayed()
        rule.runOnIdle { period.value = TrafficTimeframe.ALL }
        rule.onNodeWithText("Clear history?").assertDoesNotExist()
        rule.runOnIdle { assertEquals(emptyList<TrafficTimeframe>(), clears) }
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.onNodeWithText("Remove").performClick()
        rule.runOnIdle { assertEquals(listOf(TrafficTimeframe.ALL), clears) }
    }
}
