package ru.ozero.app.ui.stats

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var dao: FakeSessionStatsDao

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        dao = FakeSessionStatsDao()
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vm() = TrafficStatsViewModel(dao)

    @Nested
    inner class InitialState {

        @Test
        fun `default timeframe is WEEK`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertEquals(TrafficTimeframe.WEEK, vm.timeframe.value)
        }

        @Test
        fun `initial sessions is empty`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertEquals(emptyList(), vm.sessions.value)
        }

        @Test
        fun `initial summary is all zeros`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertEquals(TrafficSummary(0L, 0L, 0, 0L), vm.summary.value)
        }

        @Test
        fun `initial sessionsExpanded is false`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertFalse(vm.sessionsExpanded.value)
        }
    }

    @Nested
    inner class TimeframeSwitch {

        @Test
        fun `setTimeframe DAY queries observeFrom with 24h window`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            val beforeCall = System.currentTimeMillis()
            vm.setTimeframe(TrafficTimeframe.DAY)
            advanceUntilIdle()
            val dayMs = 24L * 3_600_000L
            assertTrue(dao.lastObserveFromSince >= beforeCall - dayMs - 1_000L)
            assertTrue(dao.lastObserveFromSince <= beforeCall)
        }

        @Test
        fun `setTimeframe ALL uses observeAll not observeFrom`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            vm.setTimeframe(TrafficTimeframe.ALL)
            advanceUntilIdle()
            assertTrue(dao.observeAllCalled)
        }

        @Test
        fun `setTimeframe clears engine filter`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(sample(1L, engineId = "byedpi"))
            vm.toggleEngineFilter("byedpi")
            advanceUntilIdle()
            assertTrue(vm.engineFilter.value.isNotEmpty())
            vm.setTimeframe(TrafficTimeframe.MONTH)
            advanceUntilIdle()
            assertTrue(vm.engineFilter.value.isEmpty())
        }
    }

    @Nested
    inner class EngineFilter {

        @Test
        fun `toggleEngineFilter adds engine to set`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            vm.toggleEngineFilter("byedpi")
            advanceUntilIdle()
            assertEquals(setOf("byedpi"), vm.engineFilter.value)
        }

        @Test
        fun `toggleEngineFilter twice removes engine`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            vm.toggleEngineFilter("byedpi")
            vm.toggleEngineFilter("byedpi")
            advanceUntilIdle()
            assertTrue(vm.engineFilter.value.isEmpty())
        }

        @Test
        fun `clearEngineFilter empties the set`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            vm.toggleEngineFilter("byedpi")
            vm.toggleEngineFilter("warp")
            advanceUntilIdle()
            vm.clearEngineFilter()
            advanceUntilIdle()
            assertTrue(vm.engineFilter.value.isEmpty())
        }

        @Test
        fun `engine filter restricts sessions to matching engine`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi"),
                sample(2L, engineId = "warp"),
                sample(3L, engineId = "byedpi"),
            )
            vm.toggleEngineFilter("warp")
            advanceUntilIdle()
            assertEquals(listOf(2L), vm.sessions.value.map { it.id })
        }

        @Test
        fun `retired transport sessions retain traffic and ids without advertising an obsolete engine`() = runTest {
            val vm = vm()
            dao.flow.value = listOf(sample(1L, "TGWSS"), sample(2L, "TGWSS:PROXY"), sample(3L, "WARP"))
            advanceUntilIdle()
            assertEquals(listOf("WARP", "—"), vm.availableEngines.value)
            assertEquals(300L, vm.summary.value.totalRx)
            assertEquals(setOf(1L, 2L, 3L), vm.sessions.value.map { it.id }.toSet())
            assertEquals("TGWSS", dao.flow.value.first().engineId)
        }

        @Test
        fun `no filter returns all engines`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi"),
                sample(2L, engineId = "warp"),
            )
            advanceUntilIdle()
            assertEquals(2, vm.sessions.value.size)
        }
    }

    @Nested
    inner class Summary {

        @Test
        fun `summary sums rx and tx across all sessions`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, rxBytes = 100L, txBytes = 50L, durationMs = 1000L),
                sample(2L, rxBytes = 200L, txBytes = 80L, durationMs = 2000L),
            )
            advanceUntilIdle()
            assertEquals(300L, vm.summary.value.totalRx)
            assertEquals(130L, vm.summary.value.totalTx)
            assertEquals(2, vm.summary.value.sessionCount)
            assertEquals(3000L, vm.summary.value.totalDurationMs)
        }

        @Test
        fun `summary reflects active engine filter`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 50L),
                sample(2L, engineId = "warp", rxBytes = 200L, txBytes = 80L),
            )
            vm.toggleEngineFilter("byedpi")
            advanceUntilIdle()
            assertEquals(100L, vm.summary.value.totalRx)
            assertEquals(50L, vm.summary.value.totalTx)
            assertEquals(1, vm.summary.value.sessionCount)
        }

        @Test
        fun `empty sessions produce zero summary`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertEquals(TrafficSummary(0L, 0L, 0, 0L), vm.summary.value)
        }
    }

    @Nested
    inner class EngineSummaries {

        @Test
        fun `groups sessions by engineId with correct totals`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 20L),
                sample(2L, engineId = "warp", rxBytes = 300L, txBytes = 50L),
                sample(3L, engineId = "byedpi", rxBytes = 50L, txBytes = 10L),
            )
            advanceUntilIdle()
            val summaries = vm.engineSummaries.value
            assertEquals(2, summaries.size)
            val byedpi = summaries.first { it.engineId == "byedpi" }
            assertEquals(150L, byedpi.rx)
            assertEquals(30L, byedpi.tx)
            assertEquals(2, byedpi.sessionCount)
            val warp = summaries.first { it.engineId == "warp" }
            assertEquals(300L, warp.rx)
        }

        @Test
        fun `engine summaries sorted by total traffic descending`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 0L),
                sample(2L, engineId = "warp", rxBytes = 500L, txBytes = 0L),
            )
            advanceUntilIdle()
            assertEquals("warp", vm.engineSummaries.value.first().engineId)
        }

        @Test
        fun `single engine produces one summary entry`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi"),
                sample(2L, engineId = "byedpi"),
            )
            advanceUntilIdle()
            assertEquals(1, vm.engineSummaries.value.size)
        }
    }

    @Nested
    inner class ChartData {

        @Test
        fun `empty sessions produce empty chart`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertEquals(TrafficChartData.Empty, vm.chartData.value)
        }

        @Test
        fun `chart lines include ENGINE_ID_ALL key`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            val now = System.currentTimeMillis()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 50L, startedAt = now - 1_000L),
            )
            advanceUntilIdle()
            assertTrue(vm.chartData.value.lines.containsKey(ENGINE_ID_ALL))
        }

        @Test
        fun `chart lines include one entry per unique engine`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            val now = System.currentTimeMillis()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, startedAt = now - 1_000L),
                sample(2L, engineId = "warp", rxBytes = 200L, startedAt = now - 2_000L),
            )
            advanceUntilIdle()
            val lines = vm.chartData.value.lines
            assertTrue(lines.containsKey("byedpi"))
            assertTrue(lines.containsKey("warp"))
        }

        @Test
        fun `all line equals sum of per-engine lines at each bucket`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            val bucketMs = TrafficTimeframe.WEEK.bucketMs
            val now = (System.currentTimeMillis() / bucketMs) * bucketMs
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 10L, startedAt = now - 1_000L),
                sample(2L, engineId = "warp", rxBytes = 200L, txBytes = 20L, startedAt = now - 2_000L),
            )
            advanceUntilIdle()
            val data = vm.chartData.value
            if (data.buckets.isEmpty()) return@runTest
            val allLine = data.lines[ENGINE_ID_ALL] ?: return@runTest
            val byedpiLine = data.lines["byedpi"] ?: LongArray(allLine.size).asList()
            val warpLine = data.lines["warp"] ?: LongArray(allLine.size).asList()
            allLine.forEachIndexed { i, total ->
                assertEquals(byedpiLine[i] + warpLine[i], total)
            }
        }

        @Test
        fun `single session produces non-empty bucket list`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
            advanceUntilIdle()
            assertTrue(vm.chartData.value.buckets.isNotEmpty())
        }

        @Test
        fun `DAY chart spans full timeframe buckets for sparse sessions`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            vm.setTimeframe(TrafficTimeframe.DAY)
            dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
            advanceUntilIdle()
            assertTrue(vm.chartData.value.buckets.size >= 24)
        }

        @Test
        fun `WEEK chart spans full timeframe buckets for sparse sessions`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
            advanceUntilIdle()
            assertTrue(vm.chartData.value.buckets.size >= 7)
        }

        @Test
        fun `ALL chart has at least two buckets for single sparse session`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            vm.setTimeframe(TrafficTimeframe.ALL)
            dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
            advanceUntilIdle()
            assertTrue(vm.chartData.value.buckets.size >= 2)
        }

        @Test
        fun `chart respects engine filter`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            val now = System.currentTimeMillis()
            dao.flow.value = listOf(
                sample(1L, engineId = "byedpi", rxBytes = 100L, startedAt = now - 1_000L),
                sample(2L, engineId = "warp", rxBytes = 200L, startedAt = now - 2_000L),
            )
            vm.toggleEngineFilter("byedpi")
            advanceUntilIdle()
            val lines = vm.chartData.value.lines
            assertFalse(lines.containsKey("warp"), "filtered-out engine must not appear in chart")
        }
    }

    @Test
    fun `deleting last matching session preserves selection until explicit reset`() = runTest {
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "A", startedAt = now - 10_000L),
            sample(2L, engineId = "B", startedAt = now - 8_000L, rxBytes = 300L, txBytes = 400L),
        )
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        advanceUntilIdle()
        assertEquals(listOf(1L), vm.sessions.value.map { it.id })

        vm.deleteSession(1L)
        advanceUntilIdle()

        assertEquals(listOf("B"), vm.availableEngines.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(emptyList(), vm.sessions.value)
        assertEquals(TrafficSummary(0L, 0L, 0, 0L), vm.summary.value)
        assertEquals(TrafficChartData.Empty, vm.chartData.value)
        assertEquals(listOf(1L), dao.deletedIds)

        vm.clearEngineFilter()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.engineFilter.value)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
        assertEquals(TrafficSummary(300L, 400L, 1, 5_000L), vm.summary.value)
    }

    @Test
    fun `removing one selected engine preserves both choices and matching returns`() = runTest {
        val now = System.currentTimeMillis()
        val first = sample(1L, engineId = "A", startedAt = now - 15_000L)
        val second = sample(2L, engineId = "B", startedAt = now - 10_000L)
        val other = sample(3L, engineId = "C", startedAt = now - 6_000L)
        dao.flow.value = listOf(first, second, other)
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        vm.toggleEngineFilter("B")
        advanceUntilIdle()

        vm.deleteSession(1L)
        advanceUntilIdle()
        assertEquals(listOf("B", "C"), vm.availableEngines.value)
        assertEquals(setOf("A", "B"), vm.engineFilter.value)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })

        val updated = second.copy(rxBytes = 450L)
        dao.flow.value = listOf(updated, other)
        advanceUntilIdle()
        assertEquals(setOf("A", "B"), vm.engineFilter.value)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
        assertEquals(450L, vm.summary.value.totalRx)

        dao.flow.value = listOf(updated, other, first.copy(id = 4L))
        advanceUntilIdle()
        assertEquals(setOf("A", "B"), vm.engineFilter.value)
        assertEquals(setOf(2L, 4L), vm.sessions.value.map { it.id }.toSet())
    }

    @Test
    fun `clearing completed history preserves selection for returning matching sessions`() = runTest {
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "A", startedAt = now - 10_000L),
            sample(2L, engineId = "B", startedAt = now - 8_000L),
        )
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        advanceUntilIdle()

        vm.clearSessions()
        advanceUntilIdle()
        assertEquals(emptyList(), vm.availableEngines.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(emptyList(), vm.sessions.value)

        val other = sample(3L, engineId = "B", startedAt = now - 6_000L)
        dao.flow.value = listOf(other)
        advanceUntilIdle()
        assertEquals(emptyList(), vm.sessions.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        dao.flow.value = listOf(other, sample(4L, engineId = "A", startedAt = now - 4_000L))
        advanceUntilIdle()
        assertEquals(listOf(4L), vm.sessions.value.map { it.id })
        assertEquals(1, vm.summary.value.sessionCount)
        assertEquals(1, dao.clearCompletedCalls)
    }

    @Test
    fun `passive history refresh preserves period and filter until selected engine returns`() = runTest {
        val now = System.currentTimeMillis()
        val first = sample(1L, engineId = "A", startedAt = now - 10_000L)
        val second = sample(2L, engineId = "B", startedAt = now - 8_000L)
        dao.flow.value = listOf(first, second)
        val vm = vm()
        advanceUntilIdle()
        vm.setTimeframe(TrafficTimeframe.MONTH)
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        advanceUntilIdle()

        dao.flow.value = listOf(second)
        advanceUntilIdle()
        assertEquals(TrafficTimeframe.MONTH, vm.timeframe.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(emptyList(), vm.sessions.value)
        assertEquals(TrafficChartData.Empty, vm.chartData.value)
        dao.flow.value = emptyList()
        advanceUntilIdle()
        assertEquals(setOf("A"), vm.engineFilter.value)

        dao.flow.value = listOf(second, first.copy(id = 3L, rxBytes = 5_000L))
        advanceUntilIdle()
        assertEquals(TrafficTimeframe.MONTH, vm.timeframe.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(listOf(3L), vm.sessions.value.map { it.id })
        assertEquals(5_000L, vm.summary.value.totalRx)
    }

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

    @Nested
    inner class SessionSortTests {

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
            dao.flow.value = listOf(
                sample(1L, startedAt = 100L),
                sample(2L, startedAt = 300L),
            )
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
    }

    @Nested
    inner class DrillDown {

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
                sample(id = id.toLong(), startedAt = id.toLong())
            }
            advanceUntilIdle()

            assertEquals(total, vm.summary.value.sessionCount)
            assertEquals(TrafficStatsViewModel.DRILLDOWN_SESSION_LIMIT, vm.sessions.value.size)
            assertEquals(total.toLong(), vm.sessions.value.first().id)
        }
    }

    @Nested
    inner class AvailableEngines {

        @Test
        fun `availableEngines collects unique sorted engine ids`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            dao.flow.value = listOf(
                sample(1L, engineId = "warp"),
                sample(2L, engineId = "byedpi"),
                sample(3L, engineId = "warp"),
            )
            advanceUntilIdle()
            assertEquals(listOf("byedpi", "warp"), vm.availableEngines.value)
        }

        @Test
        fun `empty dao produces empty availableEngines`() = runTest {
            val vm = vm()
            advanceUntilIdle()
            assertEquals(emptyList(), vm.availableEngines.value)
        }
    }

    private fun sample(
        id: Long,
        engineId: String = "byedpi",
        startedAt: Long = id * 1_000L,
        durationMs: Long = 5_000L,
        rxBytes: Long = 100L,
        txBytes: Long = 200L,
    ) = SessionStatsEntity(
        id = id,
        engineId = engineId,
        startedAt = startedAt,
        endedAt = startedAt + durationMs,
        rxBytes = rxBytes,
        txBytes = txBytes,
        durationMs = durationMs,
        finalStatus = SessionStatsEntity.STATUS_DISCONNECTED,
    )

    private class FakeSessionStatsDao : SessionStatsDao {
        val flow = MutableStateFlow<List<SessionStatsEntity>>(emptyList())
        var lastObserveFromSince: Long = -1L
        var observeAllCalled: Boolean = false
        val deletedIds = mutableListOf<Long>()
        var clearCompletedCalls: Int = 0
        var failDelete: Boolean = false
        var cancelDelete: Boolean = false
        var failClear: Boolean = false

        override fun observeRecent(limit: Int): Flow<List<SessionStatsEntity>> = flow

        override fun observeFrom(since: Long): Flow<List<SessionStatsEntity>> {
            lastObserveFromSince = since
            return flow
        }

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
            if (cancelDelete) throw CancellationException("synthetic cancelled history write")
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
