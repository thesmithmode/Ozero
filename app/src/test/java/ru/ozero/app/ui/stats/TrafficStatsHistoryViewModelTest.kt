package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsHistoryViewModelTest : TrafficStatsViewModelFixture() {
    @Test
    fun `deleteSession removes session by id`() = runTest {
        dao.flow.value = listOf(sample(1L), sample(2L))
        val vm = vm()

        vm.deleteSession(1L)
        advanceUntilIdle()

        assertEquals(listOf(1L), dao.deletedIds)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `clearSessions removes completed history`() = runTest {
        dao.flow.value = listOf(sample(1L), sample(2L))
        val vm = vm()

        vm.clearSessions()
        advanceUntilIdle()

        assertEquals(1, dao.clearCompletedCalls)
        assertEquals(emptyList(), vm.sessions.value)
    }

    @Test
    fun `failed deletion keeps saved history and allows a deliberate retry`() = runTest {
        dao.flow.value = listOf(sample(1L), sample(2L))
        val vm = vm()
        advanceUntilIdle()

        dao.failDelete = true
        vm.deleteSession(1L)
        advanceUntilIdle()
        assertEquals(setOf(1L, 2L), vm.sessions.value.map { it.id }.toSet())
        assertEquals(emptyList(), dao.deletedIds)

        dao.failDelete = false
        vm.deleteSession(1L)
        advanceUntilIdle()
        assertEquals(listOf(1L), dao.deletedIds)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `failed clear keeps saved history and allows a deliberate retry`() = runTest {
        dao.flow.value = listOf(sample(1L), sample(2L))
        val vm = vm()
        advanceUntilIdle()

        dao.failClear = true
        vm.clearSessions()
        advanceUntilIdle()
        assertEquals(setOf(1L, 2L), vm.sessions.value.map { it.id }.toSet())
        assertEquals(0, dao.clearCompletedCalls)

        dao.failClear = false
        vm.clearSessions()
        advanceUntilIdle()
        assertEquals(1, dao.clearCompletedCalls)
        assertEquals(emptyList(), vm.sessions.value)
    }

    @Test
    fun `newer history failure survives stale acknowledgement and cancellation is not a failure`() = runTest {
        dao.flow.value = listOf(sample(1L), sample(2L))
        val vm = vm()
        advanceUntilIdle()

        dao.failDelete = true
        vm.deleteSession(1L)
        advanceUntilIdle()
        val deletion = checkNotNull(vm.historyMutationFailure.value)
        assertEquals(HistoryMutationAction.DELETE, deletion.action)

        dao.failClear = true
        vm.clearSessions()
        advanceUntilIdle()
        val clear = checkNotNull(vm.historyMutationFailure.value)
        assertEquals(HistoryMutationAction.CLEAR, clear.action)
        assertTrue(clear.id > deletion.id)
        vm.dismissHistoryMutationFailure(deletion.id)
        assertEquals(clear, vm.historyMutationFailure.value)
        vm.dismissHistoryMutationFailure(clear.id)
        assertEquals(null, vm.historyMutationFailure.value)
        vm.dismissHistoryMutationFailure(deletion.id)
        assertEquals(null, vm.historyMutationFailure.value)
        assertEquals(setOf(1L, 2L), vm.sessions.value.map { it.id }.toSet())

        dao.failDelete = false
        dao.cancelDelete = true
        vm.deleteSession(1L)
        advanceUntilIdle()
        assertEquals(null, vm.historyMutationFailure.value)
        assertEquals(emptyList(), dao.deletedIds)
        assertEquals(setOf(1L, 2L), vm.sessions.value.map { it.id }.toSet())

        dao.cancelDelete = false
        vm.deleteSession(1L)
        advanceUntilIdle()
        assertEquals(listOf(1L), dao.deletedIds)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `default sort is TIME_DESC`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(SessionSort.TIME_DESC, vm.sessionSort.value)
    }

    @Test
    fun `setSessionSort TIME_ASC orders oldest first`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(sample(1L), sample(2L))
        vm.setSessionSort(SessionSort.TIME_ASC)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `setSessionSort TRAFFIC_DESC orders by rx plus tx descending`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, rxBytes = 100L, txBytes = 100L),
            sample(2L, rxBytes = 500L, txBytes = 0L),
            sample(3L, rxBytes = 50L, txBytes = 50L),
        )
        vm.setSessionSort(SessionSort.TRAFFIC_DESC)
        advanceUntilIdle()
        assertEquals(listOf(2L, 1L, 3L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `setSessionSort DURATION_DESC orders by duration descending`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, durationMs = 1_000L),
            sample(2L, durationMs = 5_000L),
            sample(3L, durationMs = 2_000L),
        )
        vm.setSessionSort(SessionSort.DURATION_DESC)
        advanceUntilIdle()
        assertEquals(listOf(2L, 3L, 1L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `setSessionsExpanded true makes sessionsExpanded true`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.setSessionsExpanded(true)
        advanceUntilIdle()
        assertTrue(vm.sessionsExpanded.value)
    }

    @Test
    fun `setSessionsExpanded false collapses`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.setSessionsExpanded(true)
        vm.setSessionsExpanded(false)
        advanceUntilIdle()
        assertFalse(vm.sessionsExpanded.value)
    }

    @Test
    fun `sessions drilldown is capped while summary keeps full count`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        val total = TrafficStatsViewModel.DRILLDOWN_SESSION_LIMIT + 25
        dao.flow.value = (1..total).map { id ->
            sample(id = id.toLong())
        }
        advanceUntilIdle()

        assertEquals(total, vm.summary.value.sessionCount)
        assertEquals(TrafficStatsViewModel.DRILLDOWN_SESSION_LIMIT, vm.sessions.value.size)
        assertEquals(total.toLong(), vm.sessions.value.first().id)
    }
}
