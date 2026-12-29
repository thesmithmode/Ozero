package ru.ozero.commonvpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogRecoveryBoundaryTest : EngineWatchdogFixture() {
    @Test
    fun `exhausted peer recovery delegates once to automatic continuation`() = runTest {
        val plugin = failingPeer()
        val controller = connectedController(plugin.id)
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            plugins = setOf(plugin), controller = controller, tunFd = null,
            killswitch = false, stopCount = stops, retry = { claims.add(it) },
        )

        watchdog.startPeerWatchdog(plugin.id)
        advanceTimeBy(75_000)
        runCurrent()

        assertEquals(3, plugin.recoverCalls)
        assertEquals(listOf(plugin.id), claims)
        assertEquals(0, stops.get())
        assertIs<TunnelState.Connected>(controller.state.value)
        watchdog.cancelWatchers()
    }

    @Test
    fun `peer recovery exhaustion while stopping cannot claim retry or stop again`() = runTest {
        val plugin = failingPeer()
        val controller = connectedController(plugin.id)
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            plugins = setOf(plugin), controller = controller, tunFd = null,
            killswitch = false, stopping = true, stopCount = stops, retry = { claims.add(it) },
        )

        watchdog.startPeerWatchdog(plugin.id)
        advanceTimeBy(75_000)
        runCurrent()

        assertEquals(3, plugin.recoverCalls)
        assertEquals(emptyList(), claims)
        assertEquals(0, stops.get())
        assertIs<TunnelState.Connected>(controller.state.value)
        watchdog.cancelWatchers()
    }

    @Test
    fun `routed probe exhaustion while stopping cannot claim retry or stop again`() = runTest {
        val plugin = FakeWatchdogPlugin(probeResults = listOf(ProbeResult.Failure("offline")))
        val controller = connectedController(plugin.id)
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            plugins = setOf(plugin), controller = controller, tunFd = null,
            killswitch = false, stopping = true, stopCount = stops, retry = { claims.add(it) },
        )

        watchdog.startRoutedProbeWatchdog(plugin.id)
        advanceTimeBy(3 * EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
        runCurrent()

        assertEquals(3, plugin.probeCalls)
        assertEquals(emptyList(), claims)
        assertEquals(0, stops.get())
        assertIs<TunnelState.Connected>(controller.state.value)
        watchdog.cancelWatchers()
    }

    @Test
    fun `binder death for a different engine cannot claim the active connection`() = runTest {
        val controller = connectedController(EngineId.WARP)
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            controller = controller, tunFd = null, killswitch = false,
            stopCount = stops, retry = { claims.add(it) },
        )

        assertFalse(watchdog.handleEngineFailure(EngineId.SINGBOX, "binder-died"))

        assertEquals(emptyList(), claims)
        assertEquals(0, stops.get())
        assertEquals(EngineId.WARP, assertIs<TunnelState.Connected>(controller.state.value).engineId)
    }

    @Test
    fun `binder death during connection fails the attempt without claiming continuation`() = runTest {
        val controller = TunnelController().apply {
            onProbing(EngineId.SINGBOX)
            onConnecting(EngineId.SINGBOX)
        }
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            controller = controller, tunFd = null, killswitch = false,
            stopCount = stops, retry = { claims.add(it) },
        )

        assertFalse(watchdog.handleEngineFailure(EngineId.SINGBOX, "binder-died"))

        assertEquals(emptyList(), claims)
        assertEquals(1, stops.get())
        assertEquals(EngineId.SINGBOX, assertIs<TunnelState.Failed>(controller.state.value).engineId)
    }

    @Test
    fun `replacing routed watchdog with missing probe engine cancels previous watcher`() = runTest {
        val plugin = FakeWatchdogPlugin()
        val watchdog = watchdog(
            plugins = setOf(plugin), controller = connectedController(plugin.id), tunFd = null, killswitch = false,
        )

        watchdog.startRoutedProbeWatchdog(plugin.id)
        advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
        runCurrent()
        assertEquals(1, plugin.probeCalls)

        watchdog.startRoutedProbeWatchdog(plugin.id, EngineId.BYEDPI)
        advanceTimeBy(3 * EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
        runCurrent()

        assertEquals(1, plugin.probeCalls)
        watchdog.cancelWatchers()
    }

    @Test
    fun `cancelled peer recovery does not trigger a retry or stop the connection`() = runTest {
        val base = failingPeer()
        val plugin = object : EnginePlugin by base {
            override suspend fun recover(): EnginePlugin.RecoverResult {
                throw CancellationException("recovery cancelled")
            }
        }
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val controller = connectedController(plugin.id)
        val watchdog = watchdog(
            plugins = setOf(plugin), controller = controller, tunFd = null,
            killswitch = false, stopCount = stops, retry = { claims.add(it) },
        )

        watchdog.startPeerWatchdog(plugin.id)
        val job = watchdog.currentJob("peerWatchJobRef")
        advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
        runCurrent()

        assertTrue(job.isCancelled)
        assertEquals(emptyList(), claims)
        assertEquals(0, stops.get())
        assertIs<TunnelState.Connected>(controller.state.value)
    }

    private fun failingPeer() = FakeWatchdogPlugin(
        stats = listOf(EngineStats(activeConnections = 0)),
        recoverResults = listOf(EnginePlugin.RecoverResult.Failed("offline")),
        policy = EnginePlugin.PeerWatchdogPolicy(
            timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
            recoverBeforeFirstPeer = true,
        ),
    )
}
