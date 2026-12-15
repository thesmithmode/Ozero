package ru.ozero.desktop.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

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
