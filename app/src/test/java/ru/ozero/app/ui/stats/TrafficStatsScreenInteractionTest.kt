package ru.ozero.app.ui.stats

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficStatsScreenInteractionTest {
    @get:Rule val rule = createComposeRule()

    private val dao = History()
    private lateinit var model: TrafficStatsViewModel
    private lateinit var view: View
    private val scale = mutableStateOf(1f)
    private var backs = 0

    private fun label(id: Int) = ApplicationProvider.getApplicationContext<Application>().getString(id)

    private fun render(rows: List<SessionStatsEntity>) {
        dao.flow.value = rows
        rule.runOnUiThread { model = TrafficStatsViewModel(dao) }
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme { TrafficStatsScreen(onBack = { backs++ }, viewModel = model) }
            }
        }
        rule.waitForIdle()
    }

    private fun session(id: Long, engine: String, bytes: Long) = SessionStatsEntity(
        id = id,
        engineId = engine,
        startedAt = System.currentTimeMillis() - id * 60_000L,
        endedAt = System.currentTimeMillis() - id * 60_000L + 10_000L,
        durationMs = 10_000L,
        rxBytes = bytes,
        txBytes = bytes / 2,
        finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
    )

    private val rows get() = listOf(session(1, "BYEDPI", 1024), session(2, "legacy", 2048))

    private fun expand(count: Int) {
        val suffix = if (count == 0) "" else " ($count)"
        rule.onNodeWithText(label(R.string.stats_traffic_sessions) + suffix).performScrollTo().performClick()
        rule.waitForIdle()
    }

    @Test
    fun clearConfirmationCanBeReopenedWhenPeriodChanges() {
        render(rows)
        expand(2)
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.runOnUiThread { model.setTimeframe(TrafficTimeframe.DAY) }
        rule.waitForIdle()
        rule.onNodeWithText(label(R.string.stats_history_clear_message)).assertDoesNotExist()
        rule.onNodeWithTag("clear_sessions").performScrollTo().performClick()
        rule.onNodeWithText(label(R.string.stats_history_clear_message)).assertIsDisplayed()
        rule.onNodeWithText(label(R.string.stats_history_clear_confirm)).performClick()
        rule.waitForIdle()
        assertEquals(1, dao.clearCompletedCalls)
    }

    @Test
    fun newEngineSessionKeepsAnOpenClearConfirmationUntilUserDecision() {
        val first = session(1, "WARP", 1024)
        val next = session(2, "SINGBOX", 2048)
        val running = session(3, "WARP", 0).copy(endedAt = null, finalStatus = SessionStatsEntity.STATUS_RUNNING)
        render(listOf(first))
        expand(1)
        rule.onNodeWithTag("clear_sessions").performClick()
        val message = rule.onNodeWithText(label(R.string.stats_history_clear_message))
        message.assertIsDisplayed()
        rule.runOnIdle { dao.flow.value = listOf(first, next, running) }
        rule.waitForIdle()
        rule.waitUntil(5_000) { model.sessions.value.size == 3 }
        message.assertIsDisplayed()
        rule.onNodeWithText(label(R.string.stats_history_clear_cancel)).performClick()
        assertEquals(0, dao.clearCompletedCalls)
        assertEquals(listOf(first, next, running), dao.flow.value)
        rule.onNodeWithTag("clear_sessions").performScrollTo().performClick()
        message.assertIsDisplayed()
        rule.onNodeWithText(label(R.string.stats_history_clear_confirm)).performClick()
        rule.waitForIdle()
        assertEquals(1, dao.clearCompletedCalls)
        assertEquals(listOf(running), dao.flow.value)
    }

    @Test
    fun emptyHistoryCanExpandAndCollapseWithoutOfferingDestructiveActions() {
        render(emptyList())
        rule.onNodeWithTag(TrafficStatsTestTags.CHART).assertDoesNotExist()
        expand(0)
        rule.onNodeWithTag("sort_menu").assertIsDisplayed()
        rule.onNodeWithTag("clear_sessions").assertDoesNotExist()
        rule.onNodeWithTag("session_card").assertDoesNotExist()
        expand(0)
        rule.onNodeWithTag("sort_menu").assertDoesNotExist()
        rule.onNode(hasClickAction() and !hasAnyAncestor(hasScrollToIndexAction())).performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun filterResetAndTimeframeSelectionRestoreAllEngines() {
        render(rows)
        val reset = label(R.string.stats_history_filter_clear)
        rule.onNodeWithText(reset).assertDoesNotExist()
        rule.onNodeWithTag("engine_filter_legacy").performClick()
        rule.runOnIdle { assertEquals(setOf("legacy"), model.engineFilter.value) }
        rule.runOnIdle { assertEquals(listOf(2L), model.sessions.value.map { it.id }) }
        rule.onNodeWithText(reset).performClick()
        rule.onNodeWithText(reset).assertDoesNotExist()
        rule.runOnIdle { assertEquals(2, model.summary.value.sessionCount) }
        rule.onNodeWithTag("engine_filter_BYEDPI").performClick()
        TrafficTimeframe.entries.forEach { period ->
            rule.onNodeWithTag("tf_" + period.name.lowercase()).performScrollTo().performClick()
            rule.runOnIdle {
                assertEquals(period, model.timeframe.value)
                assertTrue(model.engineFilter.value.isEmpty())
                assertEquals(2, model.engineSummaries.value.size)
            }
        }
        assertTrue(dao.observeAllCalled)
    }

    @Test
    fun multipleEngineSelectionsUpdateSummaryAndVisibleSessionsTogether() {
        val third = session(3, "SINGBOX", 4096)
        render(rows + third)
        expand(3)

        rule.onNodeWithTag("engine_filter_BYEDPI").performClick()
        rule.onNodeWithTag("engine_filter_legacy").performClick()
        rule.runOnIdle {
            assertEquals(setOf("BYEDPI", "legacy"), model.engineFilter.value)
            assertEquals(3072L, model.summary.value.totalRx)
            assertEquals(1536L, model.summary.value.totalTx)
            assertEquals(setOf(1L, 2L), model.sessions.value.map { it.id }.toSet())
        }
        rule.onNodeWithTag("delete_session_1").assertExists()
        rule.onNodeWithTag("delete_session_2").assertExists()
        rule.onNodeWithTag("delete_session_3").assertDoesNotExist()

        rule.onNodeWithTag("engine_filter_BYEDPI").performClick()
        rule.runOnIdle {
            assertEquals(setOf("legacy"), model.engineFilter.value)
            assertEquals(2048L, model.summary.value.totalRx)
            assertEquals(listOf(2L), model.sessions.value.map { it.id })
        }
        rule.onNodeWithTag("delete_session_1").assertDoesNotExist()
        rule.onNodeWithTag("delete_session_2").assertExists()
        rule.onNodeWithText(label(R.string.stats_history_filter_clear)).performClick()
        rule.runOnIdle {
            assertTrue(model.engineFilter.value.isEmpty())
            assertEquals(7168L, model.summary.value.totalRx)
            assertEquals(3, model.summary.value.sessionCount)
        }
        rule.onNodeWithTag("delete_session_3").assertExists()
    }

    @Test
    fun sortingChangesTheOrderOfRenderedHistoryRows() {
        val data = listOf(
            session(1, "BYEDPI", 1024).copy(durationMs = 30_000L),
            session(2, "legacy", 4096).copy(durationMs = 10_000L),
            session(3, "SINGBOX", 2048).copy(durationMs = 20_000L),
        )
        render(data)
        expand(3)

        fun assertOrder(ids: List<Long>) {
            val positions = ids.map { id ->
                rule.onNodeWithTag("delete_session_$id").fetchSemanticsNode().boundsInRoot.top
            }
            assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
        }

        assertOrder(listOf(1, 2, 3))
        val choices = listOf(
            R.string.stats_history_sort_time_asc to listOf(3L, 2L, 1L),
            R.string.stats_history_sort_traffic_desc to listOf(2L, 3L, 1L),
            R.string.stats_history_sort_duration_desc to listOf(1L, 3L, 2L),
        )
        choices.forEach { (text, expected) ->
            rule.onNodeWithTag("sort_menu").performClick()
            rule.onNodeWithText(label(text), substring = true).performClick()
            rule.runOnIdle { assertEquals(expected, model.sessions.value.map { it.id }) }
            assertOrder(expected)
        }
    }

    @Test
    fun sessionSortMenuMarksCurrentOrderAndDeleteTargetsTheSelectedRow() {
        render(rows)
        expand(2)
        rule.onAllNodesWithTag("session_card").assertCountEquals(2)
        val choices = linkedMapOf(
            SessionSort.TIME_DESC to R.string.stats_history_sort_time_desc,
            SessionSort.TIME_ASC to R.string.stats_history_sort_time_asc,
            SessionSort.TRAFFIC_DESC to R.string.stats_history_sort_traffic_desc,
            SessionSort.DURATION_DESC to R.string.stats_history_sort_duration_desc,
        )
        choices.forEach { (sort, stringId) ->
            rule.onNodeWithTag("sort_menu").performClick()
            rule.onNodeWithText("✓ " + label(choices.getValue(model.sessionSort.value))).assertIsDisplayed()
            rule.onNodeWithText(label(stringId), substring = true).performClick()
            rule.runOnIdle { assertEquals(sort, model.sessionSort.value) }
        }
        rule.onNodeWithTag("delete_session_2").performScrollTo().performClick()
        rule.onNodeWithTag("delete_session_2").assertDoesNotExist()
        rule.onNodeWithTag("delete_session_1").assertExists()
        rule.onNodeWithTag("engine_filter_BYEDPI").assertDoesNotExist()
        assertEquals(listOf(2L), dao.deletedIds)
        assertEquals(0, dao.clearCompletedCalls)
    }

    @Test
    fun cancellingClearPreservesAllRowsAndConfirmationKeepsTheRunningSession() {
        val running = session(3, "BYEDPI", 0).copy(endedAt = null, finalStatus = SessionStatsEntity.STATUS_RUNNING)
        render(rows + running)
        expand(3)
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.onNodeWithText(label(R.string.stats_history_clear_message)).assertIsDisplayed()
        rule.onNodeWithText(label(R.string.stats_history_clear_cancel)).performClick()
        rule.onNodeWithText(label(R.string.stats_history_clear_title)).assertDoesNotExist()
        assertEquals(0, dao.clearCompletedCalls)
        rule.onAllNodesWithTag("session_card").assertCountEquals(3)
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.onNodeWithText(label(R.string.stats_history_clear_confirm)).performClick()
        rule.onNodeWithTag("delete_session_3").assertExists()
        rule.onAllNodesWithTag("session_card").assertCountEquals(1)
        assertEquals(listOf(running), dao.flow.value)
        assertEquals(1, dao.clearCompletedCalls)
    }

    @Test
    fun deletingFilteredSessionLeavesSelectionVisibleAndResetRevealsRemainingRows() {
        render(rows)
        val reset = label(R.string.stats_history_filter_clear)
        rule.onNodeWithTag("engine_filter_legacy").performClick()
        expand(1)
        rule.onNodeWithTag("delete_session_2").performScrollTo().performClick()
        rule.onNodeWithTag("delete_session_2").assertDoesNotExist()
        rule.onNodeWithTag(TrafficStatsTestTags.CHART).assertDoesNotExist()
        rule.onNodeWithTag("clear_sessions").assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(listOf("BYEDPI"), model.availableEngines.value)
            assertEquals(setOf("legacy"), model.engineFilter.value)
            assertEquals(emptyList<SessionStatsEntity>(), model.sessions.value)
        }
        rule.onNodeWithTag("engine_filter_legacy").assertIsDisplayed()
        rule.onNodeWithText(reset).assertIsDisplayed().performClick()
        rule.runOnIdle {
            assertTrue(model.engineFilter.value.isEmpty())
            assertEquals(listOf(1L), model.sessions.value.map { it.id })
        }
        rule.onNodeWithTag("delete_session_1").assertExists()
        rule.onNodeWithText(reset).assertDoesNotExist()
        assertEquals(listOf(2L), dao.deletedIds)
    }

    @Test
    fun unavailableSelectionCanBeDeselectedEvenWhenHistoryIsEmpty() {
        render(rows)
        val reset = label(R.string.stats_history_filter_clear)
        rule.onNodeWithTag("engine_filter_legacy").performClick()
        rule.runOnIdle { dao.flow.value = emptyList() }
        rule.onNodeWithTag(TrafficStatsTestTags.CHART).assertDoesNotExist()
        rule.onNodeWithText(reset).assertIsDisplayed()
        rule.runOnIdle {
            assertTrue(model.availableEngines.value.isEmpty())
            assertEquals(setOf("legacy"), model.engineFilter.value)
        }
        rule.onNodeWithTag("engine_filter_legacy").assertIsDisplayed().performClick()
        rule.onNodeWithText(reset).assertDoesNotExist()
        rule.runOnIdle {
            assertTrue(model.engineFilter.value.isEmpty())
            dao.flow.value = listOf(session(1, "BYEDPI", 1024))
        }
        rule.runOnIdle { assertEquals(listOf(1L), model.sessions.value.map { it.id }) }
    }

    @Test
    fun failedDeleteShowsFeedbackAndLeavesRowsAvailableForRetry() {
        render(rows)
        expand(2)
        val failure = label(R.string.stats_history_write_failed)

        rule.onNodeWithText(failure).assertDoesNotExist()
        rule.runOnIdle { dao.failDelete = true }
        rule.onNodeWithTag("delete_session_2").performScrollTo().performClick()
        rule.onNodeWithText(failure).assertIsDisplayed()
        rule.runOnIdle { assertEquals(HistoryMutationAction.DELETE, model.historyMutationFailure.value?.action) }
        rule.onAllNodesWithTag("session_card").assertCountEquals(2)
        assertEquals(emptyList<Long>(), dao.deletedIds)

        rule.runOnIdle { dao.failDelete = false }
        rule.onNodeWithTag("delete_session_2").performScrollTo().performClick()
        rule.onNodeWithTag("delete_session_2").assertDoesNotExist()
        assertEquals(listOf(2L), dao.deletedIds)
    }

    @Test
    fun failedClearShowsFeedbackAndLeavesRowsAvailableForRetry() {
        render(rows.take(1))
        expand(1)
        val failure = label(R.string.stats_history_write_failed)

        rule.onNodeWithText(failure).assertDoesNotExist()
        rule.runOnIdle { dao.failClear = true }
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.onNodeWithText(label(R.string.stats_history_clear_confirm)).performClick()
        rule.onNodeWithText(failure).assertIsDisplayed()
        rule.runOnIdle { assertEquals(HistoryMutationAction.CLEAR, model.historyMutationFailure.value?.action) }
        rule.onNodeWithTag("delete_session_1").assertExists()
        assertEquals(0, dao.clearCompletedCalls)

        rule.runOnIdle { dao.failClear = false }
        rule.onNodeWithTag("clear_sessions").performClick()
        rule.onNodeWithText(label(R.string.stats_history_clear_confirm)).performClick()
        rule.onNodeWithTag("delete_session_1").assertDoesNotExist()
        assertEquals(1, dao.clearCompletedCalls)
    }

    @Test
    fun chartUsesFewerAxisLabelsAtLargeScaleAndRendersZeroAndMissingData() {
        render(rows)
        fun checkAxes(x: Int, y: Int) {
            rule.onNodeWithTag(TrafficStatsTestTags.CHART_PLOT).assertIsDisplayed()
            val axes = listOf(TrafficStatsTestTags.CHART_X_AXIS to x, TrafficStatsTestTags.CHART_Y_AXIS to y)
            axes.forEach { (tag, count) ->
                rule.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).assertCountEquals(count)
            }
            rule.runOnIdle {
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                bitmap.recycle()
            }
        }
        checkAxes(5, 6)
        rule.runOnIdle { scale.value = 1.4f }
        checkAxes(3, 4)
        rule.runOnIdle { dao.flow.value = listOf(session(1, "BYEDPI", 0)) }
        checkAxes(3, 4)
        rule.runOnIdle { dao.flow.value = emptyList() }
        rule.onNodeWithTag(TrafficStatsTestTags.CHART).assertDoesNotExist()
    }

    private class History : SessionStatsDao {
        val flow = MutableStateFlow<List<SessionStatsEntity>>(emptyList())
        var observeAllCalled: Boolean = false
        val deletedIds = mutableListOf<Long>()
        var clearCompletedCalls: Int = 0
        var failDelete = false
        var failClear = false

        override fun observeRecent(limit: Int): Flow<List<SessionStatsEntity>> = flow

        override fun observeFrom(since: Long): Flow<List<SessionStatsEntity>> = flow

        override fun observeAll(): Flow<List<SessionStatsEntity>> {
            observeAllCalled = true
            return flow
        }

        override suspend fun insertStart(entity: SessionStatsEntity): Long = 0L

        override suspend fun updateEnd(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            finalStatus: String,
        ) = Unit

        override suspend fun deleteOlderThan(olderThan: Long): Int = 0

        override suspend fun deleteById(id: Long): Int {
            if (failDelete) throw IOException("synthetic local deletion failure")
            deletedIds += id
            flow.value = flow.value.filterNot { it.id == id }
            return 1
        }

        override suspend fun deleteCompleted(): Int {
            if (failClear) throw IOException("synthetic local clear failure")
            clearCompletedCalls += 1
            val count = flow.value.count { it.endedAt != null }
            flow.value = flow.value.filter { it.endedAt == null }
            return count
        }
    }
}
