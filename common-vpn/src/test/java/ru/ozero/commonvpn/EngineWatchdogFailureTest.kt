package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogFailureTest : EngineWatchdogFixture() {
    @Test
    fun `handleEngineFailure ignores failures while stopping`() = runTest {
        val controller = connectedController(EngineId.BYEDPI)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopping = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "stopping")

        assertFalse(handled)
        assertEquals(0, stopCount.get())
        assertIs<TunnelState.Connected>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure without killswitch stops vpn and marks engine dead`() = runTest {
        val controller = connectedController(EngineId.BYEDPI)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = false,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "boom")

        assertFalse(handled)
        assertEquals(1, stopCount.get())
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure active with killswitch stops native tunnel gateway`() = runTest {
        val stopLatch = CountDownLatch(1)
        val tunnelGateway = mockk<HevTunnelGateway>()
        every { tunnelGateway.stop() } answers {
            stopLatch.countDown()
            Unit
        }
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = connectedController(EngineId.BYEDPI),
            tunFd = mockk(relaxed = true),
            killswitch = true,
            tunnelGateway = tunnelGateway,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "fatal")

        assertTrue(handled)
        assertTrue(stopLatch.await(1, TimeUnit.SECONDS))
        verify(exactly = 1) { tunnelGateway.stop() }
    }

    @Test
    fun `handleEngineFailure for failed state with same engine enters killswitch`() = runTest {
        val controller = TunnelController().apply {
            onProbing(EngineId.BYEDPI)
            onConnecting(EngineId.BYEDPI)
            onEngineStarted(EngineId.BYEDPI, socksPort = 1080)
            onEngineDied(EngineId.BYEDPI, "already failed")
        }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "failed state retry")

        assertTrue(handled)
        assertEquals(0, stopCount.get())
        assertTrue(controller.killswitchActive.value)
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure ignores inactive engine`() = runTest {
        val controller = connectedController(EngineId.BYEDPI)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "inactive")

        assertFalse(handled)
        assertEquals(0, stopCount.get())
        assertIs<TunnelState.Connected>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure active with killswitch cancels health peer and stagnation jobs`() = runTest {
        val plugin = FakeWatchdogPlugin(
            id = EngineId.BYEDPI,
            stats = listOf(EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.Success),
        )
        val health = degradingHealthMonitor()
        val stopCount = AtomicReference(0)
        val controller = connectedController(EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
        watchdog.startPeerWatchdog(EngineId.BYEDPI)
        watchdog.startStagnationWatchdog(EngineId.BYEDPI)
        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "killswitch cancels jobs")
        runCurrent()
        health.shutdown()

        assertTrue(handled)
        assertEquals(0, stopCount.get())
        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `handleEngineFailure ignores probing state for different engine`() = runTest {
        val controller = TunnelController().apply { onProbing(EngineId.BYEDPI) }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "different probe")

        assertFalse(handled)
        assertEquals(0, stopCount.get())
        assertIs<TunnelState.Probing>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure connecting state for same engine is active`() = runTest {
        val controller = TunnelController().apply {
            onProbing(EngineId.WARP)
            onConnecting(EngineId.WARP)
        }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = null,
            killswitch = false,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "connect failed")

        assertFalse(handled)
        assertEquals(1, stopCount.get())
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure uses lockdown startup fd as blocking tun`() = runTest {
        val controller = connectedController(EngineId.BYEDPI)
        val notification = mockk<OzeroNotificationFactory>(relaxed = true)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = null,
            lockdownFd = mockk(relaxed = true),
            killswitch = true,
            notificationFactory = notification,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "startup failed")

        assertTrue(handled)
        assertTrue(controller.killswitchActive.value)
        verify(exactly = 1) { notification.notifyStats(any()) }
    }

    @Test
    fun `handleEngineFailure enters killswitch even when chain stop throws`() = runTest {
        val chain = mockk<ChainOrchestrator>()
        val gateway = mockk<HevTunnelGateway>()
        val gatewayAttempted = CountDownLatch(1)
        val controller = connectedController(EngineId.BYEDPI)
        val notification = mockk<OzeroNotificationFactory>(relaxed = true)
        val watchdog = watchdog(
            scope = backgroundScope,
            chain = chain,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            notificationFactory = notification,
            tunnelGateway = gateway,
        )
        coEvery { chain.stop() } throws IllegalStateException("stop failed")
        every { gateway.stop() } answers {
            gatewayAttempted.countDown()
            throw IllegalStateException("gateway stop failed")
        }

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "fatal")
        runCurrent()

        assertTrue(handled)
        assertTrue(controller.killswitchActive.value)
        assertTrue(gatewayAttempted.await(2, TimeUnit.SECONDS))
        verify(exactly = 1) { notification.notifyStats(any()) }
    }

    @Test
    fun `handleEngineFailure failed state for same engine is still active`() = runTest {
        val controller = connectedController(EngineId.WARP).apply {
            onEngineDied(EngineId.WARP, "previous failure")
        }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = null,
            killswitch = false,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "second failure")

        assertFalse(handled)
        assertEquals(1, stopCount.get())
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure ignores idle and disconnecting states`() = runTest {
        val idleController = TunnelController()
        val idleStops = AtomicReference(0)
        val idleWatchdog = watchdog(
            scope = backgroundScope,
            controller = idleController,
            tunFd = null,
            killswitch = false,
            stopCount = idleStops,
        )

        val idleHandled = idleWatchdog.handleEngineFailure(EngineId.WARP, "idle")

        val disconnectingController = connectedController(EngineId.WARP).apply { onDisconnecting() }
        val disconnectingStops = AtomicReference(0)
        val disconnectingWatchdog = watchdog(
            scope = backgroundScope,
            controller = disconnectingController,
            tunFd = null,
            killswitch = false,
            stopCount = disconnectingStops,
        )

        val disconnectingHandled = disconnectingWatchdog.handleEngineFailure(EngineId.WARP, "disconnecting")

        assertFalse(idleHandled)
        assertFalse(disconnectingHandled)
        assertEquals(0, idleStops.get())
        assertEquals(0, disconnectingStops.get())
    }

    @Test
    fun `handleEngineFailure active with killswitch enters killswitch and cancels jobs`() = runTest {
        val plugin = FakeWatchdogPlugin(
            id = EngineId.BYEDPI,
            stats = listOf(
                EngineStats(activeConnections = 1),
                EngineStats(activeConnections = 0),
            ),
            recoverResults = listOf(EnginePlugin.RecoverResult.Success),
        )
        val controller = connectedController(EngineId.BYEDPI)
        val statsJob = Job()
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            statsJob = statsJob,
            killswitch = true,
            stopCount = stopCount,
        )

        watchdog.startPeerWatchdog(EngineId.BYEDPI)

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "peer watchdog")

        assertTrue(handled)
        assertEquals(0, stopCount.get())
        assertIs<TunnelState.Failed>(controller.state.value)
        assertTrue(controller.killswitchActive.value)
        assertTrue(statsJob.isCancelled)
        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `handleEngineFailure probing state without engine id is treated as active`() = runTest {
        val controller = TunnelController().apply { onProbing() }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "startup")

        assertTrue(handled)
        assertEquals(0, stopCount.get())
        assertTrue(controller.killswitchActive.value)
    }

    @Test
    fun `handleEngineFailure probing state for same engine is active`() = runTest {
        val controller = TunnelController().apply { onProbing(EngineId.WARP) }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "probe failed")

        assertTrue(handled)
        assertEquals(0, stopCount.get())
        assertTrue(controller.killswitchActive.value)
    }

    @Test
    fun `handleEngineFailure connecting state for different engine is inactive`() = runTest {
        val controller = TunnelController().apply {
            onProbing(EngineId.BYEDPI)
            onConnecting(EngineId.BYEDPI)
        }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "stale connect failure")

        assertFalse(handled)
        assertEquals(0, stopCount.get())
        assertEquals(TunnelState.Connecting(EngineId.BYEDPI), controller.state.value)
    }

    @Test
    fun `handleEngineFailure stops vpn when tun missing and killswitch enabled`() = runTest {
        val controller = connectedController(EngineId.BYEDPI)
        val statsJob = Job()
        val notification = mockk<OzeroNotificationFactory>(relaxed = true)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = null,
            statsJob = statsJob,
            killswitch = true,
            notificationFactory = notification,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "boom")

        assertFalse(handled)
        assertFalse(controller.killswitchActive.value)
        assertFalse(statsJob.isCancelled)
        assertEquals(1, stopCount.get())
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure connected with killswitch but no blocking tun stops vpn`() = runTest {
        val controller = connectedController(EngineId.BYEDPI)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = null,
            lockdownFd = null,
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.BYEDPI, "no fd")

        assertFalse(handled)
        assertEquals(1, stopCount.get())
        assertFalse(controller.killswitchActive.value)
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `handleEngineFailure failed state with different engine is ignored`() = runTest {
        val controller = connectedController(EngineId.BYEDPI).apply {
            onEngineDied(EngineId.BYEDPI, "first")
        }
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopCount = stopCount,
        )

        val handled = watchdog.handleEngineFailure(EngineId.WARP, "other")

        assertFalse(handled)
        assertEquals(0, stopCount.get())
        val state = controller.state.value
        assertIs<TunnelState.Failed>(state)
        assertEquals(EngineId.BYEDPI, state.engineId)
    }

    @Test
    fun `routed probe failure cannot stop a tunnel if active state became unavailable`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.SINGBOX, probeResults = listOf(ProbeResult.Failure("offline")))
        val controller = mockk<TunnelController>()
        every { controller.state } throws IllegalStateException("controller unavailable")
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            plugins = setOf(plugin),
            controller = controller,
            tunFd = null,
            killswitch = false,
            stopCount = stops,
        )
        watchdog.startRoutedProbeWatchdog(plugin.id)
        advanceTimeBy(3 * EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
        runCurrent()
        val job = watchdog.currentJob("routedProbeWatchJobRef")
        assertTrue(job.isCompleted)
        assertFalse(job.isCancelled)
        assertEquals(3, plugin.probeCalls)
        assertEquals(0, stops.get())
        watchdog.cancelWatchers()
    }
}
