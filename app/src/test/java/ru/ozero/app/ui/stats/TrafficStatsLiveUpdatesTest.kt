package ru.ozero.app.ui.stats

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w720dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsLiveUpdatesTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val first = SessionStatsEntity(id = 3, engineId = "one", startedAt = 1000, rxBytes = 2048)
    private val second = SessionStatsEntity(id = 7, engineId = "two", startedAt = 2000, txBytes = 5120)
    private val buckets = List(5) { it * 3_600_000L }
    private val single = TrafficChartData(buckets, mapOf("one" to listOf(0L, 2048L, 0L, 0L, 0L)))
    private val mixed = TrafficChartData(
        buckets,
        single.lines + mapOf(
            "two" to listOf(0L, 0L, 5120L, 0L, 0L),
            ENGINE_ID_ALL to listOf(0L, 2048L, 5120L, 0L, 0L),
        ),
    )
    private val initial = TrafficStatsScreenState(
        timeframe = TrafficTimeframe.DAY,
        engineFilter = emptySet(),
        availableEngines = listOf("one", "two"),
        summary = TrafficSummary(2048, 5120, 2, 0),
        engineSummaries = listOf(EngineSummary("one", 2048, 0, 1), EngineSummary("two", 0, 5120, 1)),
        chartData = mixed,
        sessions = listOf(second, first),
        sessionsExpanded = true,
        sessionSort = SessionSort.TIME_DESC,
    )
    private val state = mutableStateOf(initial)
    private val scale = mutableStateOf(1f)
    private val events = mutableListOf<String>()
    private val callbacks = TrafficStatsScreenCallbacks(
        onBack = { events += "back" },
        onTimeframeSelect = { state.value = state.value.copy(timeframe = it) },
        onEngineToggle = { events += "toggle:$it" },
        onEngineClear = { events += "reset" },
        onSessionsExpandedChange = { state.value = state.value.copy(sessionsExpanded = it) },
        onSessionSortSelect = { state.value = state.value.copy(sessionSort = it) },
        onClearSessions = { events += "clear" },
        onDeleteSession = { events += "delete:$it" },
    )

    private fun render(): StateRestorationTester = StateRestorationTester(rule).also { tester ->
        tester.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme { TrafficStatsScreenContent(state.value, callbacks) }
            }
        }
    }

    private fun tag(value: String) = rule.onNodeWithTag(value)
    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    private fun aggregateLegend() = rule.onNode(
        hasText(rule.activity.getString(R.string.stats_traffic_all_engines)) and !hasClickAction(),
    )

    private fun axis(tag: String) =
        rule.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }

    @Test
    fun periodChangeClosesConfirmationForPreviousHistory() {
        state.value = initial.copy(historyRequestId = 1L)
        render()
        tag("clear_sessions").performClick()
        text(R.string.stats_history_clear_title).assertIsDisplayed()
        rule.runOnIdle { state.value = state.value.copy(historyRequestId = 2L) }
        text(R.string.stats_history_clear_title).assertDoesNotExist()
        rule.runOnIdle { assertEquals(emptyList<String>(), events) }
    }

    @Test
    fun confirmationAndExistingRowsDispatchToTheHostThatOwnsTheScreenAtClickTime() {
        val host = mutableStateOf("old")
        rule.setContent {
            val owner = host.value
            OzeroTheme {
                TrafficStatsScreenContent(
                    initial,
                    callbacks.copy(
                        onBack = { events += "$owner:back" },
                        onDeleteSession = { events += "$owner:delete:$it" },
                        onClearSessions = { events += "$owner:clear" },
                        onEngineToggle = { events += "$owner:filter:$it" },
                        onTimeframeSelect = { events += "$owner:time:$it" },
                    ),
                )
            }
        }
        tag("engine_filter_one").performClick()
        tag("clear_sessions").performClick()
        text(R.string.stats_history_clear_title).assertIsDisplayed()
        rule.runOnIdle { host.value = "new" }
        text(R.string.stats_history_clear_confirm).performClick()
        text(R.string.stats_history_clear_title).assertDoesNotExist()
        tag("delete_session_7").performClick()
        tag("engine_filter_one").performClick()
        tag("tf_year").performClick()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.runOnIdle {
            assertEquals(
                listOf("old:filter:one", "new:clear", "new:delete:7", "new:filter:one", "new:time:YEAR", "new:back"),
                events,
            )
        }
    }

    @Test
    fun timeLabelsReformatWithUnchangedDataAndReadaptToLargeText() {
        render()
        val formats = mapOf(
            TrafficTimeframe.DAY to "HH:mm",
            TrafficTimeframe.WEEK to "dd.MM",
            TrafficTimeframe.MONTH to "dd.MM",
            TrafficTimeframe.YEAR to "MM.yy",
            TrafficTimeframe.ALL to "MM.yy",
        )
        for ((period, format) in formats) {
            val chip = tag("tf_" + period.name.lowercase())
            chip.performClick()
            chip.assertIsSelected()
            val formatter = SimpleDateFormat(format, Locale.getDefault())
            assertEquals(buckets.map { formatter.format(Date(it)) }, axis(TrafficStatsTestTags.CHART_X_AXIS))
        }
        rule.runOnIdle {
            scale.value = 1.25f
            state.value = initial
        }
        val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
        val expected = listOf(0, 2, 4).map { formatter.format(Date(buckets[it])) }
        assertEquals(expected, axis(TrafficStatsTestTags.CHART_X_AXIS))
        val peak = axis(TrafficStatsTestTags.CHART_Y_AXIS).first()
        rule.runOnIdle { state.value = initial.copy(chartData = single) }
        assertEquals(expected, axis(TrafficStatsTestTags.CHART_X_AXIS))
        assertEquals(BytesFormatter.humanReadable(5120), peak)
        assertEquals(BytesFormatter.humanReadable(2048), axis(TrafficStatsTestTags.CHART_Y_AXIS).first())
    }

    @Test
    fun legendAndEngineControlsDisappearAndReturnIndependentlyOfSessionExpansion() {
        render()
        aggregateLegend().assertIsDisplayed()
        tag("engine_filter_two").assertIsNotSelected().performClick()
        rule.runOnIdle {
            state.value = initial.copy(
                engineFilter = setOf("two"),
                chartData = single.copy(lines = mapOf("two" to mixed.lines.getValue("two"))),
                engineSummaries = initial.engineSummaries.takeLast(1),
                sessions = listOf(second),
                summary = TrafficSummary(0, 5120, 1, 0),
            )
        }
        tag("engine_filter_two").assertIsSelected()
        aggregateLegend().assertDoesNotExist()
        text(R.string.stats_history_filter_clear).performClick()
        tag("delete_session_3").assertDoesNotExist()
        tag("delete_session_7").assertIsDisplayed()
        rule.runOnIdle {
            state.value = state.value.copy(
                engineFilter = emptySet(),
                availableEngines = listOf("two"),
                chartData = TrafficChartData(listOf(0), mapOf("two" to listOf(5120L))),
            )
        }
        tag("engine_filter_two").assertDoesNotExist()
        tag(TrafficStatsTestTags.CHART).assertDoesNotExist()
        tag("delete_session_7").performClick()
        rule.runOnIdle { state.value = initial.copy(availableEngines = listOf("two", "one")) }
        tag("engine_filter_one").assertIsNotSelected().performClick()
        aggregateLegend().assertIsDisplayed()
        rule.onAllNodesWithTag("session_card").assertCountEquals(2)
        rule.runOnIdle { assertEquals(listOf("toggle:two", "reset", "delete:7", "toggle:one"), events) }
    }

    @Test
    fun reorderedRowsAndLiveTrafficChangesKeepDeletionBoundToTheSameSession() {
        val tester = render()
        val changed = first.copy(rxBytes = 8192, txBytes = 16384, durationMs = 62_000)
        val traffic = rule.activity.getString(
            R.string.stats_history_traffic,
            BytesFormatter.humanReadable(changed.rxBytes),
            BytesFormatter.humanReadable(changed.txBytes),
        )
        rule.runOnIdle {
            state.value = initial.copy(sessions = listOf(changed, second), sessionSort = SessionSort.TIME_ASC)
            scale.value = 1.15f
        }
        rule.onNodeWithText(traffic).assertIsDisplayed()
        tag("delete_session_3").performClick()
        rule.runOnIdle { state.value = state.value.copy(sessions = listOf(second)) }
        rule.onNodeWithText(traffic).assertDoesNotExist()
        rule.onAllNodesWithTag("session_card").assertCountEquals(1)
        tester.emulateSavedInstanceStateRestore()
        tag("delete_session_7").performClick()
        rule.runOnIdle { state.value = state.value.copy(sessions = emptyList()) }
        tag("clear_sessions").assertDoesNotExist()
        tag("sort_menu").assertIsDisplayed()
        rule.onAllNodesWithTag("session_card").assertCountEquals(0)
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.runOnIdle { assertEquals(listOf("delete:3", "delete:7", "back"), events) }
    }
}
