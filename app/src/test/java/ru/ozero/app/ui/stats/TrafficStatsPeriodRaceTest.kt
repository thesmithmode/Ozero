package ru.ozero.app.ui.stats

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.SessionStatsDao
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsPeriodRaceTest : TrafficStatsViewModelFixture() {
    @Test
    fun deleteFromLoadingScreenCannotRemoveARowThatAppearsLater() = runTest {
        val row = sample(1L)
        dao.flow.value = listOf(row)
        val model = vm()
        val loading = model.screenState.value
        assertFalse(loading.historyReady)
        advanceUntilIdle()
        val loaded = model.screenState.value
        assertTrue(loaded.historyReady)
        assertEquals(listOf(row), loaded.sessions)

        model.deleteDisplayedSession(loading, row.id)
        advanceUntilIdle()
        assertEquals(emptyList(), dao.deletedIds)
        assertEquals(listOf(row), dao.flow.value)

        model.deleteDisplayedSession(loaded, row.id)
        advanceUntilIdle()
        assertEquals(listOf(row.id), dao.deletedIds)
        assertEquals(emptyList(), model.screenState.value.sessions)
    }

    @Test
    fun periodSwitchKeepsOneConsistentSnapshotAndRejectsRowsOutsideIt() = runTest {
        val now = 1_800_000_000_000L
        val day = requireNotNull(TrafficTimeframe.DAY.periodMs)
        val recent = sample(1, startedAt = now - day / 2)
        val older = sample(2, startedAt = now - 2 * day)
        dao.flow.value = listOf(recent, older)
        val ready = CompletableDeferred<Unit>()
        val store = object : SessionStatsDao by dao {
            override fun observeFrom(since: Long) = flow {
                ready.await()
                emitAll(dao.flow.map { rows -> rows.filter { it.startedAt >= since } })
            }
        }
        val model = TrafficStatsViewModel(store) { now }
        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        val old = model.screenState.value
        assertEquals(TrafficTimeframe.ALL, old.timeframe)
        assertEquals(listOf(recent, older), old.sessions)
        assertEquals(2, old.summary.sessionCount)

        model.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()
        val waiting = model.screenState.value
        assertEquals(old.timeframe, waiting.timeframe)
        assertEquals(old.sessions, waiting.sessions)
        assertEquals(old.summary, waiting.summary)
        ready.complete(Unit)
        advanceUntilIdle()
        val current = model.screenState.value
        assertEquals(TrafficTimeframe.DAY, current.timeframe)
        assertEquals(listOf(recent), current.sessions)
        assertEquals(1, current.summary.sessionCount)
        assertNotEquals(old.historyRequestId, current.historyRequestId)
        model.deleteDisplayedSession(current, older.id)
        model.deleteDisplayedSession(current, recent.id)
        advanceUntilIdle()
        assertEquals(listOf(recent.id), dao.deletedIds)
        assertEquals(listOf(older), dao.flow.value)
    }

    @Test
    fun actionsOnVisibleHistoryRemainEffectiveWhileTheNextPeriodLoads() = runTest {
        val now = 1_800_000_000_000L
        val recent = sample(1, startedAt = now - 1_000)
        val older = sample(2, startedAt = now - 2_000)
        dao.flow.value = listOf(recent, older)
        val ready = CompletableDeferred<Unit>()
        val store = object : SessionStatsDao by dao {
            override fun observeFrom(since: Long) = flow {
                ready.await()
                emitAll(dao.flow.map { rows -> rows.filter { it.startedAt >= since } })
            }
        }
        val model = TrafficStatsViewModel(store) { now }
        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        val visible = model.screenState.value
        model.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()

        model.deleteDisplayedSession(visible, older.id)
        model.clearSessions()
        ready.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(older.id), dao.deletedIds)
        assertEquals(1, dao.clearCompletedCalls)
        assertEquals(emptyList(), dao.flow.value)
    }

    @Test
    fun handlerForStillVisibleSnapshotCanDeleteItsRowAfterModelAdvances() = runTest {
        val now = 1_800_000_000_000L
        val older = sample(1, startedAt = now - 2 * requireNotNull(TrafficTimeframe.DAY.periodMs))
        dao.flow.value = listOf(older)
        val model = TrafficStatsViewModel(dao) { now }
        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        val rendered = model.screenState.value
        model.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()
        assertEquals(emptyList(), model.screenState.value.sessions)

        model.deleteDisplayedSession(rendered, older.id)
        advanceUntilIdle()
        assertEquals(listOf(older.id), dao.deletedIds)
    }
}
