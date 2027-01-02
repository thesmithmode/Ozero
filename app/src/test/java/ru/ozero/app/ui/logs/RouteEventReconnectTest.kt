package ru.ozero.app.ui.logs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath

@OptIn(ExperimentalCoroutinesApi::class)
class RouteEventReconnectTest {
    private val old = RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 1)
    private val later = RouteLogEvent(2, RouteNetwork.UDP, RoutePath.PROXY, 2)

    @Test
    fun `clear while disconnected is applied on reconnect without removing later events`() = runTest {
        val snapshots = RouteEventSnapshots()
        val remote = FakeRouteSource(mutableListOf(10L to old, 30L to later))
        snapshots.beginClear(20L)
        snapshots.refresh(null)
        assertEquals(emptyList<RouteLogEvent>(), snapshots.events.value)
        snapshots.refresh(remote)
        assertEquals(listOf(later), snapshots.events.value)
        assertEquals(listOf(later), remote.events.map { it.second })
    }

    @Test
    fun `cancelled clear remains pending and is retried on reconnect`() = runTest {
        val snapshots = RouteEventSnapshots()
        val started = CompletableDeferred<Unit>()
        val remote = FakeRouteSource(mutableListOf(10L to old, 30L to later), started)
        snapshots.beginClear(20L)
        val job = launch { snapshots.refresh(remote) }
        runCurrent()
        started.await()
        job.cancelAndJoin()
        snapshots.refresh(FakeRouteSource(remote.events))
        assertEquals(listOf(later), snapshots.events.value)
    }

    @Test
    fun `clear requested during an in flight clear remains pending`() = runTest {
        val snapshots = RouteEventSnapshots()
        val started = CompletableDeferred<Unit>()
        val remote = FakeRouteSource(mutableListOf(10L to old, 30L to later), started)
        snapshots.beginClear(20L)
        val job = launch { snapshots.refresh(remote) }
        runCurrent()
        started.await()
        snapshots.beginClear(40L)
        job.cancelAndJoin()
        snapshots.refresh(FakeRouteSource(remote.events))
        assertEquals(emptyList<RouteLogEvent>(), snapshots.events.value)
    }

    @Test
    fun `failed clear remains pending for the next poll`() = runTest {
        val snapshots = RouteEventSnapshots()
        val failing = object : RouteEventSource {
            override suspend fun clearBefore(cutoffNanos: Long) {
                error("disconnected")
            }
            override suspend fun read() = listOf(old)
        }
        val remote = FakeRouteSource(mutableListOf(10L to old, 30L to later))
        snapshots.beginClear(20L)
        snapshots.refresh(failing)
        assertEquals(emptyList<RouteLogEvent>(), snapshots.events.value)
        snapshots.refresh(remote)
        assertEquals(listOf(later), snapshots.events.value)
    }

    @Test
    fun `old connection cannot acknowledge clear after reconnection`() = runTest {
        val snapshots = RouteEventSnapshots()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val oldSource = object : RouteEventSource {
            override suspend fun clearBefore(cutoffNanos: Long) {
                started.complete(Unit)
                resume.await()
            }
            override suspend fun read() = listOf(old)
        }
        val newSource = FakeRouteSource(mutableListOf(10L to old, 30L to later))
        snapshots.beginClear(20L)
        val job = launch { snapshots.refresh(oldSource) }
        runCurrent()
        started.await()
        snapshots.invalidate()
        resume.complete(Unit)
        job.join()
        snapshots.refresh(newSource)
        assertEquals(listOf(later), snapshots.events.value)
        assertEquals(listOf(later), newSource.events.map { it.second })
    }

    @Test
    fun `late local acknowledgement cannot take ownership of a newer cutoff`() = runTest {
        val snapshots = RouteEventSnapshots()
        val remote = FakeRouteSource(mutableListOf(15L to old, 30L to later))
        snapshots.beginClear(10L)
        snapshots.beginClear(20L)
        snapshots.finishClear(10L)
        snapshots.update(snapshots.generation, listOf(old))
        assertEquals(emptyList<RouteLogEvent>(), snapshots.events.value)
        snapshots.refresh(remote)
        assertEquals(listOf(later), snapshots.events.value)
        assertEquals(listOf(30L to later), remote.events)
    }

    @Test
    fun `read completing after clear cannot replace the post clear snapshot`() = runTest {
        val snapshots = RouteEventSnapshots()
        val result = CompletableDeferred<List<RouteLogEvent>>()
        val slow = object : RouteEventSource {
            override suspend fun clearBefore(cutoffNanos: Long) = error("unexpected clear")
            override suspend fun read() = result.await()
        }
        val read = launch { snapshots.refresh(slow) }
        runCurrent()
        snapshots.beginClear(20L)
        snapshots.refresh(FakeRouteSource(mutableListOf(30L to later)))
        result.complete(listOf(old))
        read.join()
        assertEquals(listOf(later), snapshots.events.value)
    }

    @Test
    fun `retrying a read failure after a successful clear does not repeat the clear`() = runTest {
        val snapshots = RouteEventSnapshots()
        val cleared = mutableListOf<Long>()
        var attempts = 0
        val remote = object : RouteEventSource {
            override suspend fun clearBefore(cutoffNanos: Long) {
                cleared.add(cutoffNanos)
            }

            override suspend fun read(): List<RouteLogEvent> {
                if (++attempts == 1) error("disconnected")
                return listOf(later)
            }
        }
        snapshots.update(snapshots.generation, listOf(old))
        snapshots.beginClear(20L)
        snapshots.refresh(remote)
        assertEquals(emptyList<RouteLogEvent>(), snapshots.events.value)
        snapshots.refresh(remote)
        assertEquals(listOf(20L), cleared)
        assertEquals(listOf(later), snapshots.events.value)
    }

    private class FakeRouteSource(
        val events: MutableList<Pair<Long, RouteLogEvent>>,
        private val pause: CompletableDeferred<Unit>? = null,
    ) : RouteEventSource {
        override suspend fun clearBefore(cutoff: Long) {
            pause?.let {
                it.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            events.removeAll { it.first < cutoff }
        }
        override suspend fun read(): List<RouteLogEvent> = events.map { it.second }
    }
}
