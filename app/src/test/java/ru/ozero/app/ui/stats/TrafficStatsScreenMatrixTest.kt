package ru.ozero.app.ui.stats

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun timeframeSelectionReportsEachRange() {
        val selected = mutableListOf<TrafficTimeframe>()

        composeRule.setContent {
            OzeroTheme {
                TrafficStatsScreenContent(
                    state = TrafficStatsScreenState(
                        timeframe = TrafficTimeframe.DAY,
                        engineFilter = emptySet(),
                        availableEngines = emptyList(),
                        summary = TrafficSummary(0L, 0L, 0, 0L),
                        engineSummaries = emptyList(),
                        chartData = TrafficChartData.Empty,
                        sessions = emptyList(),
                        sessionsExpanded = false,
                        sessionSort = SessionSort.TIME_DESC,
                    ),
                    callbacks = TrafficStatsScreenCallbacks(
                        onBack = {},
                        onTimeframeSelect = { selected += it },
                        onEngineToggle = {},
                        onEngineClear = {},
                        onSessionsExpandedChange = {},
                        onSessionSortSelect = {},
                        onClearSessions = {},
                        onDeleteSession = {},
                    ),
                )
            }
        }

        TrafficTimeframe.entries.forEach { timeframe ->
            composeRule.onNodeWithTag("tf_${timeframe.name.lowercase()}").performClick()
        }

        assertEquals(TrafficTimeframe.entries.toList(), selected)
    }
}
