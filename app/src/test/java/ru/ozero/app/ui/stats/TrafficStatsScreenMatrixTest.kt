package ru.ozero.app.ui.stats

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.Locale
import kotlin.math.abs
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
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.enginescore.EngineId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsScreenMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val period = mutableStateOf(TrafficTimeframe.DAY)
    private val samples = mutableStateOf(listOf(1024L))
    private val measured = TrafficStatsSessionItem("measured", "09:00", "1 KB")
    private val failed = TrafficStatsSessionItem("failed", "09:30", "No counters", "Connection failed")
    private val sessions = mutableStateOf(listOf(failed, measured))
    private val deletedIds = mutableListOf<String>()
    private val clearedPeriods = mutableListOf<TrafficTimeframe>()

    private fun renderSharedHistory() {
        val snackbar = SnackbarHostState()
        val list = LazyListState()
        val labels = TrafficStatsLabels(
            title = "History", backDescription = "Back", clearFilter = "Reset", allEngines = "All",
            sessions = "Sessions", clearDescription = "Clear", clearTitle = "Clear history?",
            clearMessage = "Remove completed sessions", clearConfirm = "Remove", clearCancel = "Cancel",
            sortDescription = "Sort", deleteDescription = "Delete",
        )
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
                        received = "1 KB", sent = "0 B",
                        sessionCountText = "${sessions.value.size} sessions",
                        chart = StatsChartData(
                            bucketCount = samples.value.size, lines = mapOf(ENGINE_ID_ALL to samples.value),
                            maximum = 1024f, axisSteps = 1, axisLabels = listOf("1 KB", "0 B"),
                            bucketLabels = emptyList(), colors = mapOf(ENGINE_ID_ALL to Color.Cyan),
                            axisColor = Color.Gray,
                        ),
                        engineSummaries = emptyList(),
                    ),
                    history = TrafficStatsHistory(
                        sessions = sessions.value, expanded = true, onToggle = {},
                        sortLabels = mapOf("time" to "Newest"), sort = "time", onSort = {},
                        onClear = { clearedPeriods += period.value },
                        onDelete = { deletedIds += it },
                    ),
                    colorForEngine = { Color.Cyan },
                    labels = labels,
                    listState = list, listTag = "history", deleteTagPrefix = "remove-", chartTag = "usage",
                )
            }
        }
    }

    @Test
    @Config(qualifiers = "w480dp-h1050dp-mdpi")
    fun singleSampleKeepsHistoryVisibleAndSecondSampleRevealsChartWithoutLosingFailedRow() {
        renderSharedHistory()
        composeRule.onNodeWithTag("usage").assertDoesNotExist()
        composeRule.onNodeWithText("Connection failed").assertIsDisplayed()
        composeRule.onNodeWithText("No counters").assertIsDisplayed()
        composeRule.onNodeWithText("09:00").assertIsDisplayed()

        composeRule.runOnIdle {
            samples.value = listOf(1024L, 0L)
            sessions.value = listOf(measured, failed)
        }
        composeRule.onNodeWithTag("usage").assertIsDisplayed()
        composeRule.onNodeWithText("Connection failed").assertIsDisplayed()
        composeRule.onNodeWithTag("remove-failed").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("failed"), deletedIds)
            sessions.value = listOf(measured)
        }
        composeRule.onNodeWithText("Connection failed").assertDoesNotExist()
        composeRule.onNodeWithText("No counters").assertDoesNotExist()
        composeRule.onNodeWithText("09:00").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w480dp-h850dp-mdpi")
    fun pendingClearRequiresFreshConfirmationWhenTheDisplayedPeriodChanges() {
        renderSharedHistory()
        composeRule.onNodeWithTag("clear_sessions").performClick()
        composeRule.onNodeWithText("Clear history?").assertIsDisplayed()
        composeRule.runOnIdle { period.value = TrafficTimeframe.ALL }
        composeRule.onNodeWithText("Clear history?").assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(clearedPeriods.isEmpty()) }

        composeRule.onNodeWithTag("clear_sessions").performClick()
        composeRule.onNodeWithText("Remove").performClick()
        composeRule.runOnIdle { assertEquals(listOf(TrafficTimeframe.ALL), clearedPeriods) }
    }

    @Test
    fun historyListRestoresTheVisibleSessionAfterRecreation() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            OzeroTheme {
                TrafficStatsList {
                    items(60, key = { it }) { index ->
                        Text("Session $index", Modifier.height(60.dp))
                    }
                }
            }
        }
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        composeRule.onNodeWithText("Session 30").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText("Session 30").assertIsDisplayed()
        composeRule.onNodeWithText("Session 0").assertDoesNotExist()
    }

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
    @Config(qualifiers = "ar-rSA-w480dp-h950dp-mdpi")
    fun arabicLastDateMatchesTheVisibleLaterTrafficPeak() {
        val firstDay = Instant.parse("2026-01-01T12:00:00Z").toEpochMilli()
        val buckets = List(3) { firstDay + it * 86_400_000L }
        val dates = buildBucketLabels(buckets, TrafficTimeframe.WEEK)
        val engine = EngineId.BYEDPI.name
        val values = listOf(0L, 0L, 1024L)
        lateinit var direction: LayoutDirection
        lateinit var view: View
        composeRule.setContent {
            direction = LocalLayoutDirection.current
            view = LocalView.current
            OzeroTheme {
                TrafficStatsScreenContent(
                    state = TrafficStatsScreenState(
                        timeframe = TrafficTimeframe.WEEK,
                        engineFilter = setOf(engine), availableEngines = listOf(engine),
                        summary = TrafficSummary(1024L, 0L, 1, 1000L),
                        engineSummaries = listOf(EngineSummary(engine, 1024L, 0L, 1)),
                        chartData = TrafficChartData(buckets, mapOf(ENGINE_ID_ALL to values, engine to values)),
                        sessions = emptyList(), sessionsExpanded = false, sessionSort = SessionSort.TIME_DESC,
                    ),
                    callbacks = TrafficStatsScreenCallbacks({}, {}, {}, {}, {}, {}, {}, {}),
                )
            }
        }
        assertEquals("ar", Locale.getDefault().language)
        assertEquals(LayoutDirection.Rtl, direction)
        val plot = composeRule.onNodeWithTag("traffic_chart_plot")
        val bounds = plot.fetchSemanticsNode().boundsInRoot
        fun labelX(date: String) = composeRule.onNode(
            hasAnyAncestor(hasTestTag("traffic_chart_x_axis")) and hasText(date), useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot.center.x - bounds.left
        val first = labelX(dates.first())
        val last = labelX(dates.last())
        assertTrue("Arabic dates retain their right-to-left chronology", first > last)
        val width = bounds.width.toInt()
        val height = bounds.height.toInt()
        val pixels = composeRule.runOnIdle {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bitmap).apply { translate(-bounds.left, -bounds.top) })
                IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
            } finally {
                bitmap.recycle()
            }
        }
        val highest = pixels.indexOf(OzeroPalette.Aqua.toArgb())
        assertTrue("the plotted series is present", highest >= 0)
        val peak = highest % width
        assertTrue("The later peak must align with the last date", abs(peak - last) < abs(peak - first))
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h950dp-mdpi")
    fun englishWeeklyInteriorDateAlignsWithThePlottedPeak() = verifyWeeklyInteriorDateAlignment()

    @Test
    @Config(qualifiers = "ar-rSA-w480dp-h950dp-mdpi")
    fun arabicWeeklyInteriorDateAlignsWithThePlottedPeak() = verifyWeeklyInteriorDateAlignment()

    private fun verifyWeeklyInteriorDateAlignment() {
        val start = Instant.parse("2026-01-01T12:00:00Z").toEpochMilli()
        val buckets = List(8) { start + it * 86_400_000L }
        val dates = buildBucketLabels(buckets, TrafficTimeframe.WEEK)
        val largeText = mutableStateOf(false)
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (largeText.value) 1.5f else 1f),
            ) {
                OzeroTheme {
                    val peak = if (largeText.value) 3 else 1
                    val labels = if (largeText.value) listOf(dates.first(), dates[2], dates.last()) else dates
                    StatsTrafficChart(
                        data = StatsChartData(
                            bucketCount = buckets.size,
                            lines = mapOf(ENGINE_ID_ALL to List(buckets.size) { if (it == peak) 1024L else 0L }),
                            maximum = 1024f, axisSteps = 3, axisLabels = listOf("1 KB", "0 B"),
                            bucketLabels = labels, colors = mapOf(ENGINE_ID_ALL to Color.Cyan),
                            axisColor = Color.Gray,
                        ),
                        modifier = Modifier.size(320.dp, 240.dp),
                    )
                }
            }
        }
        fun verify(date: String, visible: List<String>) {
            verifyWeeklyDateBounds(visible)
            val bounds = composeRule.onNodeWithTag("traffic_chart_plot").fetchSemanticsNode().boundsInRoot
            val label = composeRule.onNode(
                hasAnyAncestor(hasTestTag("traffic_chart_x_axis")) and hasText(date), useUnmergedTree = true,
            ).fetchSemanticsNode().boundsInRoot
            val width = bounds.width.toInt()
            val height = bounds.height.toInt()
            val pixels = composeRule.runOnIdle {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(bitmap).apply { translate(-bounds.left, -bounds.top) })
                    IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
                } finally {
                    bitmap.recycle()
                }
            }
            val highest = pixels.indexOf(Color.Cyan.toArgb())
            assertTrue("The plotted peak must be present", highest >= 0)
            assertEquals(
                "The date must be centered under its actual peak", (highest % width).toFloat(),
                label.center.x - bounds.left, 3f,
            )
        }
        verify(dates[1], dates)
        composeRule.runOnIdle { largeText.value = true }
        verify(dates[2], listOf(dates.first(), dates[2], dates.last()))
    }

    private fun verifyWeeklyDateBounds(visible: List<String>) {
        val nodes = visible.map { item ->
            composeRule.onNode(
                hasAnyAncestor(hasTestTag("traffic_chart_x_axis")) and hasText(item), useUnmergedTree = true,
            )
        }
        nodes.forEach { node ->
            node.assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse("Date text remains readable", layouts.single().didOverflowWidth)
            assertFalse("Date text remains readable", layouts.single().didOverflowHeight)
            val nodeBounds = node.fetchSemanticsNode().boundsInRoot
            assertEquals(
                "No date's measured text may be vertically clipped",
                layouts.single().size.height.toFloat(), nodeBounds.height, 0.5f,
            )
        }
        val labels = nodes.map { it.fetchSemanticsNode().boundsInRoot }.sortedBy { it.left }
        val axis = composeRule.onNodeWithTag("traffic_chart_x_axis").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "No date may be clipped by the axis",
            labels.all {
                it.left >= axis.left &&
                    it.top >= axis.top &&
                    it.right <= axis.right &&
                    it.bottom <= axis.bottom &&
                    it.width > 0f &&
                    it.height > 0f
            },
        )
        assertTrue(
            "Dates must not overlap",
            labels.indices.all { i ->
                (i + 1 until labels.size).all { j -> !labels[i].overlaps(labels[j]) }
            },
        )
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
