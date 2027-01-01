package ru.ozero.app.ui.stats

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.corestorage.OzeroDatabase
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1500dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsPersistenceComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val database by lazy {
        Room.inMemoryDatabaseBuilder(compose.activity.applicationContext, OzeroDatabase::class.java).build()
    }
    private val dao by lazy { database.sessionStatsDao() }
    private lateinit var model: TrafficStatsViewModel
    private val scale = mutableStateOf(1f)
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L

    private fun session(id: Long, engine: String, hoursAgo: Long, rx: Long, tx: Long) = SessionStatsEntity(
        id = id,
        engineId = engine,
        startedAt = now - hoursAgo * hour,
        endedAt = now - hoursAgo * hour + id * 1_000,
        durationMs = id * 1_000,
        rxBytes = rx,
        txBytes = tx,
        finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
    )

    private val first = session(1, "BYEDPI", 2, 1024, 256)
    private val second = session(2, "WARP", 30, 4096, 512)
    private val old = session(3, "legacy", 400 * 24, 8192, 2048)
    private val pending = SessionStatsEntity(id = 4, engineId = "WARP", startedAt = now - hour)

    private fun render() {
        runBlocking {
            listOf(old, second, first, pending).forEach { dao.insertStart(it) }
        }
        compose.runOnUiThread { model = TrafficStatsViewModel(dao) }
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme { TrafficStatsScreen(onBack = {}, viewModel = model) }
            }
        }
        awaitRows(first, second)
    }

    @After
    fun release() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        database.close()
    }

    private fun awaitRows(vararg rows: SessionStatsEntity) {
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            model.sessions.value == rows.toList() &&
                model.summary.value.sessionCount == rows.size &&
                model.summary.value.totalRx == rows.sumOf { it.rxBytes } &&
                model.summary.value.totalTx == rows.sumOf { it.txBytes }
        }
        compose.waitForIdle()
    }

    private fun label(id: Int) = compose.activity.getString(id)

    private fun click(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun expand(count: Int) {
        compose.onNodeWithText(label(R.string.stats_traffic_sessions) + " ($count)").performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun assertTotals(count: Int, rx: Long, tx: Long) {
        compose.onNodeWithText("$count " + label(R.string.stats_traffic_sessions)).assertIsDisplayed()
        compose.onNodeWithText("↓ " + BytesFormatter.humanReadable(rx)).assertIsDisplayed()
        compose.onNodeWithText("↑ " + BytesFormatter.humanReadable(tx)).assertIsDisplayed()
    }

    @Test
    fun timeWindowsQueryPersistedRowsAndMultiSelectionRebuildsTotalsAndLegend() {
        render()
        assertTotals(2, 5120, 768)
        compose.onNodeWithTag("engine_filter_legacy").assertDoesNotExist()
        click("tf_day")
        awaitRows(first)
        assertTotals(1, 1024, 256)
        compose.onNodeWithTag("engine_filter_BYEDPI").assertDoesNotExist()
        compose.onNode(hasText(label(R.string.stats_traffic_all_engines)) and !hasTestTag("tf_all"))
            .assertDoesNotExist()
        click("tf_all")
        awaitRows(first, second, old)
        assertTotals(3, 13312, 2816)
        click("engine_filter_legacy")
        awaitRows(old)
        click("engine_filter_BYEDPI")
        awaitRows(first, old)
        compose.onNodeWithTag("engine_filter_legacy").assertIsSelected()
        compose.onNodeWithTag("engine_filter_BYEDPI").assertIsSelected()
        assertTotals(2, 9216, 2304)
        compose.onNode(hasText(label(R.string.stats_traffic_all_engines)) and !hasTestTag("tf_all")).assertIsDisplayed()
        click("engine_filter_legacy")
        awaitRows(first)
        compose.onNode(hasText(label(R.string.stats_traffic_all_engines)) and !hasTestTag("tf_all"))
            .assertDoesNotExist()
        click("tf_week")
        awaitRows(first, second)
        assertTrue(model.engineFilter.value.isEmpty())
        assertTotals(2, 5120, 768)
    }

    @Test
    fun deletingFilteredSessionThenClearingCompletedHistoryRetainsAnUnfinishedDatabaseRow() {
        render()
        click("engine_filter_WARP")
        awaitRows(second)
        expand(1)
        click("delete_session_2")
        awaitRows()
        compose.onNodeWithTag("clear_sessions").assertDoesNotExist()
        compose.onNodeWithTag(TrafficStatsTestTags.CHART).assertDoesNotExist()
        assertEquals(listOf(old, first), runBlocking { dao.observeAll().first() })
        click("tf_all")
        awaitRows(first, old)
        click("clear_sessions")
        compose.onNodeWithText(label(R.string.stats_history_clear_confirm)).performClick()
        awaitRows()
        assertTrue(runBlocking { dao.observeAll().first() }.isEmpty())
        runBlocking {
            dao.updateEnd(pending.id, now, 1536, 64, hour, SessionStatsEntity.STATUS_FAILED)
        }
        val finished = pending.copy(
            endedAt = now,
            rxBytes = 1536,
            txBytes = 64,
            durationMs = hour,
            finalStatus = SessionStatsEntity.STATUS_FAILED,
        )
        awaitRows(finished)
        compose.onNodeWithTag("delete_session_4").assertIsDisplayed()
        assertTotals(1, 1536, 64)
        assertEquals(listOf(finished), runBlocking { dao.observeAll().first() })
    }

    @Test
    fun completingASessionReordersTheVisibleCardsByTrafficAndThenByDuration() {
        render()
        expand(2)
        click("sort_menu")
        compose.onNodeWithText(label(R.string.stats_history_sort_traffic_desc), substring = true).performClick()
        awaitRows(second, first)
        assertCardOrder(2, 1)
        val completed = pending.copy(
            endedAt = now,
            durationMs = hour,
            rxBytes = 2048,
            txBytes = 64,
            finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
        )
        runBlocking {
            dao.updateEnd(pending.id, now, 2048, 64, hour, completed.finalStatus)
        }
        awaitRows(second, completed, first)
        assertCardOrder(2, 4, 1)
        click("sort_menu")
        compose.onNodeWithText(label(R.string.stats_history_sort_duration_desc), substring = true).performClick()
        awaitRows(completed, second, first)
        assertCardOrder(4, 2, 1)
        click("delete_session_4")
        awaitRows(second, first)
        assertEquals(listOf(old, second, first), runBlocking { dao.observeAll().first() })
    }

    private fun assertCardOrder(vararg ids: Int) {
        val positions = ids.map { id ->
            compose.onNodeWithTag("delete_session_$id").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        }
        assertTrue(positions.zipWithNext().all { (first, next) -> first < next })
    }

    @Test
    fun changingFontScaleKeepsTheFirstMiddleAndLastCalendarLabelsForEachPeriod() {
        render()
        for ((period, pattern) in listOf(
            TrafficTimeframe.DAY to "HH:mm",
            TrafficTimeframe.WEEK to "dd.MM",
            TrafficTimeframe.MONTH to "dd.MM",
            TrafficTimeframe.YEAR to "MM.yy",
            TrafficTimeframe.ALL to "MM.yy",
        )) {
            compose.runOnIdle { scale.value = 1f }
            click("tf_" + period.name.lowercase())
            when (period) {
                TrafficTimeframe.DAY -> awaitRows(first)
                TrafficTimeframe.ALL -> awaitRows(first, second, old)
                else -> awaitRows(first, second)
            }
            try {
                compose.waitUntil(10_000) {
                    compose.waitForIdle()
                    val screen = model.screenState.value
                    screen.timeframe == period && screen.chartData == model.chartData.value
                }
            } catch (failure: ComposeTimeoutException) {
                val screen = model.screenState.value
                throw AssertionError(
                    "Expected period $period, got ${screen.timeframe}; chart data equal: " +
                        "${screen.chartData == model.chartData.value}",
                    failure,
                )
            }
            compose.waitForIdle()
            val buckets = model.chartData.value.buckets
            val format = SimpleDateFormat(pattern, Locale.getDefault())
            val full = axisLabels()
            assertEquals(5, full.size)
            val landmarks = listOf(buckets.first(), buckets[buckets.lastIndex / 2], buckets.last())
                .map { format.format(Date(it)) }
            assertEquals(landmarks, listOf(full.first(), full[2], full.last()))
            compose.runOnIdle { scale.value = 1.4f }
            assertEquals(landmarks, axisLabels())
        }
        expand(3)
        compose.onNodeWithTag("sort_menu").assertIsDisplayed()
        compose.onNodeWithTag("clear_sessions").assertIsDisplayed()
    }

    private fun axisLabels(): List<String> = compose.onAllNodes(
        hasAnyAncestor(hasTestTag(TrafficStatsTestTags.CHART_X_AXIS)),
        useUnmergedTree = true,
    ).fetchSemanticsNodes().flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
}
