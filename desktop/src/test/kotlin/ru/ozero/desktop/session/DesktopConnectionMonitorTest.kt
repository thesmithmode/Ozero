package ru.ozero.desktop.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DesktopConnectionMonitorTest {
    @TempDir
    lateinit var directory: Path

    private val idle = idleSnapshots()

    private fun monitor(
        source: AtomicReference<DesktopEngineSnapshots>,
        interval: Long = 10L,
    ): DesktopConnectionMonitor {
        val store = DesktopTrafficStatsStore(directory.resolve("traffic.json"))
        val tracker = DesktopTrafficHistoryTracker(
            store = store,
            recorder = store.sessionRecorder(),
            byeDpi = object : DesktopByeDpiTrafficSource {
                override val selectedEngineId: String? = null
                override val tunnelInterfaceName = "ozero"
            },
            linuxHost = false,
        )
        return DesktopConnectionMonitor(
            source::get,
            tracker,
            interval,
            clock = { 1_000L },
            io = Dispatchers.Unconfined,
        )
    }

    @Test
    fun `each tick publishes the new snapshot and the transition from the previous one`() = runBlocking {
        val source = AtomicReference(idle)
        val monitor = monitor(source)
        assertEquals(idle, monitor.snapshots.value)
        val starting = idle.copy(warp = idle.warp.copy(state = DesktopWarpConnection.State.STARTING))
        source.set(starting)
        val tick = monitor.tick()
        assertEquals(starting, tick.snapshots)
        assertEquals(starting, monitor.snapshots.value)
        assertEquals(listOf("STARTING"), tick.transition.events.map { it.message })
        assertTrue(monitor.tick().transition.events.isEmpty())
    }

    @Test
    fun `polling without singbox flow publishes fresh singbox state`() = runBlocking {
        val source = AtomicReference(idle)
        val monitor = monitor(source)
        val updated = idle.copy(singbox = idle.singbox.copy(state = DesktopVpnController.State.VERIFIED))
        source.set(updated)

        assertEquals(updated.singbox, monitor.tick().snapshots.singbox)
    }

    @Test
    fun `concurrent ticks serialize snapshot reads`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val activeReads = AtomicInteger()
        val maxActiveReads = AtomicInteger()
        val calls = AtomicInteger(0)
        val store = DesktopTrafficStatsStore(directory.resolve("concurrent-traffic.json"))
        val tracker = DesktopTrafficHistoryTracker(
            store = store,
            recorder = store.sessionRecorder(),
            byeDpi = object : DesktopByeDpiTrafficSource {
                override val selectedEngineId: String? = null
                override val tunnelInterfaceName = "ozero"
            },
            linuxHost = false,
        )
        val monitor = DesktopConnectionMonitor(
            read = read@{
                if (calls.getAndIncrement() == 0) return@read idle
                val concurrent = activeReads.incrementAndGet()
                maxActiveReads.updateAndGet { maxOf(it, concurrent) }
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                activeReads.decrementAndGet()
                idle
            },
            traffic = tracker,
            io = Dispatchers.IO,
            singboxState = null,
        )
        try {
            val first = async(Dispatchers.Default) { monitor.tick() }
            check(entered.await(5, TimeUnit.SECONDS))
            val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                monitor.tick()
            }
            release.countDown()
            first.await()
            second.await()
            assertEquals(3, calls.get())
            assertEquals(1, maxActiveReads.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `singbox flow updates snapshots independently of traffic polling`() = runBlocking {
        val source = AtomicReference(idle)
        val singbox = MutableStateFlow(SingboxDesktopConnection.VersionedSnapshot(0, idle.singbox))
        val store = DesktopTrafficStatsStore(directory.resolve("flow-traffic.json"))
        val monitor = DesktopConnectionMonitor(
            source::get,
            DesktopTrafficHistoryTracker(
                store = store,
                recorder = store.sessionRecorder(),
                byeDpi = object : DesktopByeDpiTrafficSource {
                    override val selectedEngineId: String? = null
                    override val tunnelInterfaceName = "ozero"
                },
                linuxHost = false,
            ),
            io = Dispatchers.Unconfined,
            singboxState = singbox,
        )
        val collector = launch { monitor.collectSingboxState() }
        val active = idle.singbox.copy(state = DesktopVpnController.State.VERIFIED)
        singbox.value = SingboxDesktopConnection.VersionedSnapshot(1, active)
        withTimeout(1_000) {
            while (monitor.snapshots.value.singbox != active) kotlinx.coroutines.yield()
        }
        assertEquals(idle.warp, monitor.snapshots.value.warp)
        val tick = monitor.tick()
        assertEquals(active, tick.snapshots.singbox)
        assertEquals(active, monitor.snapshots.value.singbox)
        assertEquals(listOf("VERIFIED"), tick.transition.events.map { it.message })
        assertTrue(monitor.tick().transition.events.isEmpty())
        collector.cancelAndJoin()
    }

    @Test
    fun `newer warp exit snapshot survives stale polling and emits transition once`() = runBlocking {
        val source = AtomicReference(idle)
        val warp = MutableStateFlow(DesktopWarpConnection.VersionedSnapshot(0, idle.warp))
        val store = DesktopTrafficStatsStore(directory.resolve("warp-flow-traffic.json"))
        val monitor = DesktopConnectionMonitor(
            source::get,
            DesktopTrafficHistoryTracker(
                store = store,
                recorder = store.sessionRecorder(),
                byeDpi = object : DesktopByeDpiTrafficSource {
                    override val selectedEngineId: String? = null
                    override val tunnelInterfaceName = "ozero"
                },
                linuxHost = false,
            ),
            io = Dispatchers.Unconfined,
            warpState = warp,
        )
        val collector = launch { monitor.collectWarpState() }
        val exited = idle.warp.copy(
            state = DesktopWarpConnection.State.FAILED,
            errorMessage = "The Linux WARP helper stopped unexpectedly.",
        )
        warp.value = DesktopWarpConnection.VersionedSnapshot(1, exited)
        withTimeout(1_000) {
            while (monitor.snapshots.value.warp != exited) kotlinx.coroutines.yield()
        }

        val tick = monitor.tick()
        assertEquals(exited, tick.snapshots.warp)
        assertEquals(listOf(exited.errorMessage), tick.transition.events.map { it.message })
        assertEquals(listOf("WARP"), tick.transition.events.map { it.component })
        assertEquals(listOf(DesktopLogStore.Level.ERROR), tick.transition.events.map { it.level })
        val nextTick = monitor.tick()
        assertEquals(exited, nextTick.snapshots.warp)
        assertTrue(nextTick.transition.events.isEmpty())
        collector.cancelAndJoin()
    }

    @Test
    fun `a tick observes an engine failure even when state collectors have not run yet`() = runBlocking {
        val singbox = MutableStateFlow(SingboxDesktopConnection.VersionedSnapshot(0, idle.singbox))
        val fptn = MutableStateFlow(FptnDesktopConnection.VersionedSnapshot(0, idle.fptn))
        val warp = MutableStateFlow(DesktopWarpConnection.VersionedSnapshot(0, idle.warp))
        val store = DesktopTrafficStatsStore(directory.resolve("delayed-collectors.json"))
        val monitor = DesktopConnectionMonitor(
            read = { idle },
            traffic = DesktopTrafficHistoryTracker(
                store,
                store.sessionRecorder(),
                object : DesktopByeDpiTrafficSource {
                    override val selectedEngineId: String? = null
                    override val tunnelInterfaceName = "ozero"
                },
                linuxHost = false,
            ),
            io = Dispatchers.Unconfined,
            singboxState = singbox,
            fptnState = fptn,
            warpState = warp,
        )
        val first = idle.singbox.copy(state = DesktopVpnController.State.FAILED, errorMessage = "singbox stopped")
        val second = idle.fptn.copy(state = DesktopVpnController.State.FAILED, errorMessage = "fptn stopped")
        val third = idle.warp.copy(state = DesktopWarpConnection.State.FAILED, errorMessage = "warp stopped")
        singbox.value = SingboxDesktopConnection.VersionedSnapshot(1, first)
        fptn.value = FptnDesktopConnection.VersionedSnapshot(1, second)
        warp.value = DesktopWarpConnection.VersionedSnapshot(1, third)

        val tick = monitor.tick()
        assertEquals(first, tick.snapshots.singbox)
        assertEquals(second, tick.snapshots.fptn)
        assertEquals(third, tick.snapshots.warp)
        assertEquals(tick.snapshots, monitor.snapshots.value)
        assertTrue(tick.transition.events.isNotEmpty())
        assertTrue(monitor.tick().transition.events.isEmpty())
    }

    @Test
    fun `run keeps observing until cancelled`() = runBlocking {
        val source = AtomicReference(idle)
        val monitor = monitor(source, interval = 5L)
        val seen = mutableListOf<DesktopVpnController.State>()
        val job = launch {
            monitor.run { tick ->
                seen += tick.snapshots.proxy.state
                if (seen.size == 2) {
                    source.set(idle.copy(proxy = idle.proxy.copy(state = DesktopVpnController.State.STARTING)))
                }
            }
        }
        withTimeout(5_000) {
            while (seen.size < 5) kotlinx.coroutines.delay(5)
        }
        job.cancelAndJoin()
        assertEquals(DesktopVpnController.State.STOPPED, seen.first())
        assertEquals(DesktopVpnController.State.STARTING, seen.last())
        val count = seen.size
        kotlinx.coroutines.delay(30)
        assertEquals(count, seen.size)
    }

    @Test
    fun `standalone and policy byedpi are read from their own owner`() {
        val failure = IllegalStateException("bind")
        val standalone = DesktopEngineSnapshots.read(
            singbox = { idle.singbox },
            warp = { idle.warp },
            proxy = { idle.proxy },
            byeDpiState = { DesktopVpnController.State.FAILED },
            byeDpiFailure = { failure },
            fptn = { idle.fptn },
            urNetwork = { idle.urNetwork },
        )
        assertEquals(DesktopVpnController.State.FAILED, standalone.byeDpiState)
        assertEquals("bind", standalone.byeDpiFailure)
        assertEquals(failure, standalone.byeDpiDiagnosticFailure)
        val policyProxy = idle.proxy.copy(
            state = DesktopVpnController.State.VERIFIED,
            engineId = DesktopEngineSnapshots.POLICY_BYEDPI_ID,
            errorMessage = "policy note",
        )
        val policy = DesktopEngineSnapshots.read(
            singbox = { idle.singbox },
            warp = { idle.warp },
            proxy = { policyProxy },
            byeDpiState = { error("standalone runtime must not be consulted") },
            byeDpiFailure = { error("standalone runtime must not be consulted") },
            fptn = { idle.fptn },
            urNetwork = { idle.urNetwork },
        )
        assertTrue(policy.policyByeDpiActive)
        assertEquals(DesktopVpnController.State.VERIFIED, policy.byeDpiState)
        assertEquals("policy note", policy.byeDpiFailure)
    }
}
