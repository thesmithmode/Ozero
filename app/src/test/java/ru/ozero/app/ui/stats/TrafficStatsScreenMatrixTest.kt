package ru.ozero.app.ui.stats

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import ru.ozero.commonvpn.BytesFormatter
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
    @Config(qualifiers = "w480dp-h950dp-mdpi")
    fun chartResetsScaleWhenTheLastSeriesDisappearsBeforeTheTimeGrid() {
        val grid = listOf(0L, 3_600_000L)
        val chart = mutableStateOf(TrafficChartData(grid, mapOf(ENGINE_ID_ALL to listOf(0L, 1024L))))
        composeRule.setContent {
            OzeroTheme {
                TrafficStatsScreenContent(
                    state = TrafficStatsScreenState(
                        timeframe = TrafficTimeframe.DAY,
                        engineFilter = emptySet(),
                        availableEngines = emptyList(),
                        summary = TrafficSummary(0L, 0L, 0, 0L),
                        engineSummaries = emptyList(),
                        chartData = chart.value,
                        sessions = emptyList(),
                        sessionsExpanded = false,
                        sessionSort = SessionSort.TIME_DESC,
                    ),
                    callbacks = TrafficStatsScreenCallbacks({}, {}, {}, {}, {}, {}, {}, {}),
                )
            }
        }
        fun axis(value: Long) = composeRule.onNode(
            hasAnyAncestor(hasTestTag(TrafficStatsTestTags.CHART_Y_AXIS)) and
                hasText(BytesFormatter.humanReadable(value)),
            useUnmergedTree = true,
        )
        axis(1024L).assertExists()
        composeRule.runOnIdle { chart.value = TrafficChartData(grid, emptyMap()) }
        axis(1024L).assertDoesNotExist()
        axis(10_240L).assertExists()
        composeRule.onNodeWithTag(TrafficStatsTestTags.CHART_X_AXIS).assertExists()
        composeRule.runOnIdle { chart.value = TrafficChartData.Empty }
        composeRule.onNodeWithTag(TrafficStatsTestTags.CHART).assertDoesNotExist()
    }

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
