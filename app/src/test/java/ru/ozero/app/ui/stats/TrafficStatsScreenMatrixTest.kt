package ru.ozero.app.ui.stats

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import ru.ozero.commonvpn.BytesFormatter
import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun sharedChartKeepsLongAxisLabelsWithAndWithoutTimeLabels() {
        val labels = listOf("8192.0 PiB", "5461.3 PiB", "2730.7 PiB", "0 B")
        val showTimeLabels = mutableStateOf(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                OzeroTheme {
                    StatsTrafficChart(
                        data = StatsChartData(
                            bucketCount = 2,
                            lines = mapOf(ENGINE_ID_ALL to listOf(0L, Long.MAX_VALUE)),
                            maximum = Long.MAX_VALUE.toFloat(),
                            axisSteps = 3,
                            axisLabels = labels,
                            bucketLabels = if (showTimeLabels.value) listOf("01.01", "02.01") else emptyList(),
                            colors = mapOf(ENGINE_ID_ALL to Color.Cyan),
                            axisColor = Color.Gray,
                        ),
                        modifier = Modifier.size(320.dp, 240.dp),
                    )
                }
            }
        }
        fun verifyAxis() {
            labels.forEach { label ->
                val layouts = mutableListOf<TextLayoutResult>()
                composeRule.onNodeWithText(label, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertEquals(label, 1, layout.lineCount)
                assertFalse(label, layout.didOverflowWidth)
                assertFalse(label, layout.didOverflowHeight)
            }
            val axis = composeRule.onNodeWithTag("traffic_chart_y_axis").fetchSemanticsNode().boundsInRoot
            val plot = composeRule.onNodeWithTag("traffic_chart_plot").fetchSemanticsNode().boundsInRoot
            assertTrue(plot.width > 0f)
            assertTrue(axis.right <= plot.left)
            assertEquals(axis.bottom, plot.bottom, 0.5f)
        }
        verifyAxis()
        val plot = composeRule.onNodeWithTag("traffic_chart_plot").fetchSemanticsNode().boundsInRoot
        val time = composeRule.onNodeWithTag("traffic_chart_x_axis").fetchSemanticsNode().boundsInRoot
        assertEquals(plot.left, time.left, 0.5f)
        assertTrue(plot.bottom <= time.top)
        composeRule.runOnIdle { showTimeLabels.value = false }
        composeRule.onNodeWithTag("traffic_chart_x_axis").assertDoesNotExist()
        verifyAxis()
        val expanded = composeRule.onNodeWithTag("traffic_chart_plot").fetchSemanticsNode().boundsInRoot
        assertTrue(expanded.height > plot.height)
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
