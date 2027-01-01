package ru.ozero.app.ui.logs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class RouteSnapshotsTransitionsMatrixTest {
    private val event = RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 1)

    @Test
    fun `older clear completion cannot release a newer pending clear`() = runTest {
        val snapshots = RouteEventSnapshots()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val cutoffs = mutableListOf<Long>()
        var reads = 0
        val source = object : RouteEventSource {
            override suspend fun clearBefore(cutoffNanos: Long) {
                cutoffs.add(cutoffNanos)
                if (cutoffNanos == 10L) {
                    started.complete(Unit)
                    resume.await()
                }
            }
            override suspend fun read(): List<RouteLogEvent> {
                reads++
                return listOf(event)
            }
        }
        snapshots.beginClear(10)
        val first = launch { snapshots.refresh(source) }
        runCurrent()
        started.await()
        snapshots.beginClear(20)
        snapshots.finishClear(10)
        snapshots.update(snapshots.generation, listOf(event))
        assertEquals(emptyList(), snapshots.events.value)
        resume.complete(Unit)
        first.join()
        assertEquals(0, reads)
        snapshots.refresh(source)
        assertEquals(listOf(10L, 20L), cutoffs)
        assertEquals(1, reads)
        assertEquals(listOf(event), snapshots.events.value)
    }

    @Test
    fun `route filter survives only while route entries or events exist`() {
        val routeEntry = LogEntry(1, LogLevel.INFO, "route", 0, "recorded")
        val initial = LogsUiState(tagFilter = "route")
        assertEquals(FILTER_ALL, initial.withRouteEvents(emptyList()).tagFilter)
        assertEquals("route", initial.withRouteEvents(listOf(event)).tagFilter)
        assertEquals("route", initial.copy(entries = listOf(routeEntry)).withRouteEvents(emptyList()).tagFilter)
        assertEquals(listOf("route"), initial.withRouteEvents(listOf(event)).filteredEntries.map { it.tag })
    }
}
