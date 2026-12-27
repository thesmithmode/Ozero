package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass")
class EngineWatchdogCoordinatorCoverageTest : EngineWatchdogFixture() {
    @Test
    fun `peer watchdog recovers after peers disappear after first peer`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 1), EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.Success),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_TIMEOUT_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog not supported stops retrying after threshold`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 1), EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.NotSupported),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_TIMEOUT_MS * 2)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog recovers before first peer when policy allows it`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 0)),
            recoverResults = listOf(EnginePlugin.RecoverResult.Failed("still offline")),
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = true,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog retries failed recovery attempts until success`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 0)),
            recoverResults = listOf(
                EnginePlugin.RecoverResult.Failed("first"),
                EnginePlugin.RecoverResult.Failed("second"),
                EnginePlugin.RecoverResult.Success,
            ),
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = true,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_RECOVER_GRACE_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_RECOVER_GRACE_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_RECOVER_GRACE_MS - 1)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(3, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog ignores zero peers before first peer by default`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 0)),
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = false,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS * 3)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `startPeerWatchdog with missing plugin is no-op`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.WARP)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(EngineId.BYEDPI),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startPeerWatchdog(EngineId.BYEDPI)
        advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
        runCurrent()
        advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_TIMEOUT_MS)
        runCurrent()

        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `restarting peer and stagnation watchdogs cancels previous jobs`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startPeerWatchdog(plugin.id)
        val firstPeer = watchdog.currentJob("peerWatchJobRef")
        watchdog.startPeerWatchdog(plugin.id)
        watchdog.startStagnationWatchdog(plugin.id)
        val firstStagnation = watchdog.currentJob("stagnationWatchJobRef")
        watchdog.startStagnationWatchdog(plugin.id)

        assertTrue(firstPeer.isCancelled)
        assertTrue(firstStagnation.isCancelled)
        watchdog.cancelWatchers()
    }

    @Test
    fun `peer watchdog converts recover exception into failed retry`() = runTest {
        val plugin = FakeWatchdogPlugin(
            stats = listOf(EngineStats(activeConnections = 1), EngineStats(activeConnections = 0)),
            recoverThrows = true,
            policy = EnginePlugin.PeerWatchdogPolicy(
                timeoutMs = EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS,
                recoverBeforeFirstPeer = false,
            ),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS * 2)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `peer watchdog swallows stats failure`() = runTest {
        val plugin = FakeWatchdogPlugin(statsThrows = true)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startPeerWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `stagnation watchdog recovers after consecutive stagnant polls`() = runTest {
        val plugin = FakeWatchdogPlugin(recoverResults = listOf(EnginePlugin.RecoverResult.Success))
        var clock = 1_000L
        val controller = TunnelController(StatsStagnationMonitor(nowMs = { clock })).apply {
            onProbing(plugin.id)
            onConnecting(plugin.id)
            onEngineStarted(plugin.id, socksPort = 1080)
        }
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            controller.updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 1))
            clock += StatsStagnationMonitor.STAGNATION_THRESHOLD_MS
            controller.updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 2))
            watchdog.startStagnationWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `stagnation watchdog resets when traffic changes`() = runTest {
        val plugin = FakeWatchdogPlugin(recoverResults = listOf(EnginePlugin.RecoverResult.Success))
        val controller = connectedController(plugin.id)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startStagnationWatchdog(plugin.id)
            controller.updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 1))
            advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_POLL_MS)
            runCurrent()
            controller.updateStats(stats(txBytes = 101, rxBytes = 100, timestampMs = 2))
            advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_POLL_MS)
            runCurrent()

            assertEquals(0, plugin.recoverCalls)
        } finally {
            watchdog.cancelWatchers()
        }
    }

    @Test
    fun `stagnation watchdog stops when recover is not supported`() = runTest {
        val plugin = FakeWatchdogPlugin(recoverResults = listOf(EnginePlugin.RecoverResult.NotSupported))
        val controller = stagnantController(plugin.id)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startStagnationWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS * 2)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `stagnation watchdog converts recover exception into failed retry`() = runTest {
        val plugin = FakeWatchdogPlugin(recoverThrows = true)
        val controller = stagnantController(plugin.id)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startStagnationWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS)
            runCurrent()
        } finally {
            watchdog.cancelWatchers()
        }

        assertEquals(1, plugin.recoverCalls)
    }

    @Test
    fun `stagnation recovery cancellation terminates watcher without retry`() = runTest {
        val plugin = mockk<EnginePlugin>()
        every { plugin.id } returns EngineId.WARP
        coEvery { plugin.recover() } throws kotlinx.coroutines.CancellationException("cancelled")
        val watchdog = watchdog(
            plugins = setOf(plugin),
            controller = stagnantController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startStagnationWatchdog(plugin.id)
        advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS * 3)
        runCurrent()

        assertTrue(watchdog.currentJob("stagnationWatchJobRef").isCancelled)
        coVerify(exactly = 1) { plugin.recover() }
        watchdog.cancelWatchers()
    }

    @Test
    fun `startStagnationWatchdog with missing plugin is no-op`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.WARP)
        val controller = stagnantController(EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startStagnationWatchdog(EngineId.BYEDPI)
        advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_POLL_MS)
        runCurrent()
        advanceTimeBy(EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS)
        runCurrent()

        assertEquals(0, plugin.recoverCalls)
    }

    @Test
    fun `starting replacement watcher cancels previous health watcher`() = runTest {
        val health = degradingHealthMonitor()
        val controller = connectedController(EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
            watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
            health.start(1080)
            advanceTimeBy(1)
            runCurrent()

            assertTrue(controller.killswitchActive.value)
        } finally {
            watchdog.cancelWatchers()
            health.shutdown()
        }
    }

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
    fun `health degraded with killswitch true but no fd logs without stop`() = runTest {
        val health = degradingHealthMonitor()
        val controller = connectedController(EngineId.BYEDPI)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            controller = controller,
            tunFd = null,
            lockdownFd = null,
            killswitch = true,
            stopCount = stopCount,
        )

        try {
            watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
            health.start(1080)
            advanceTimeBy(1)
            runCurrent()

            assertFalse(controller.killswitchActive.value)
            assertEquals(0, stopCount.get())
            assertIs<TunnelState.Connected>(controller.state.value)
        } finally {
            watchdog.cancelWatchers()
            health.shutdown()
        }
    }

    @Test
    fun `health degraded while stopping does not enter killswitch`() = runTest {
        val health = degradingHealthMonitor()
        val controller = connectedController(EngineId.BYEDPI)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
            stopping = true,
            stopCount = stopCount,
        )

        try {
            watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
            health.start(1080)
            advanceTimeBy(1)
            runCurrent()

            assertFalse(controller.killswitchActive.value)
            assertEquals(0, stopCount.get())
            assertIs<TunnelState.Connected>(controller.state.value)
        } finally {
            watchdog.cancelWatchers()
            health.shutdown()
        }
    }

    @Test
    fun `broken health source ends only that watcher and replacement still sees degradation`() = runTest {
        val health = mockk<HealthMonitor>()
        val controller = connectedController(EngineId.WARP)
        val watchdog = watchdog(
            healthMonitor = health,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )
        every { health.status } throws IllegalStateException("health unavailable")
        watchdog.startHealthKillswitchWatcher(EngineId.WARP)
        runCurrent()
        val failed = watchdog.currentJob("healthWatchJobRef")
        assertTrue(failed.isCompleted)
        assertFalse(failed.isCancelled)
        assertFalse(controller.killswitchActive.value)

        every { health.status } returns kotlinx.coroutines.flow.MutableStateFlow(HealthMonitor.Status.DEGRADED)
        watchdog.startHealthKillswitchWatcher(EngineId.WARP)
        runCurrent()
        assertTrue(controller.killswitchActive.value)
        watchdog.cancelWatchers()
    }

    @Test
    fun `health observation cancellation propagates without enabling killswitch`() = runTest {
        val health = HealthMonitor()
        val controller = connectedController(EngineId.WARP)
        val watchdog = watchdog(
            healthMonitor = health,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )
        watchdog.startHealthKillswitchWatcher(EngineId.WARP)
        runCurrent()
        val observing = watchdog.currentJob("healthWatchJobRef")
        assertTrue(observing.isActive)
        watchdog.cancelWatchers()
        runCurrent()
        assertTrue(observing.isCancelled)
        assertFalse(controller.killswitchActive.value)
        health.shutdown()
    }

    @Test
    fun `failed stagnation read permits replacement watcher and never attempts early recovery`() = runTest {
        val plugin = FakeWatchdogPlugin()
        val controller = mockk<TunnelController>()
        every { controller.stagnant } throws IllegalStateException("stats unavailable")
        val watchdog = watchdog(
            plugins = setOf(plugin),
            controller = controller,
            tunFd = null,
            killswitch = false,
        )
        watchdog.startStagnationWatchdog(plugin.id)
        runCurrent()
        val first = watchdog.currentJob("stagnationWatchJobRef")
        assertTrue(first.isCompleted)
        assertFalse(first.isCancelled)
        every { controller.stagnant } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        watchdog.startStagnationWatchdog(plugin.id)
        runCurrent()
        assertTrue(watchdog.currentJob("stagnationWatchJobRef").isActive)
        assertEquals(0, plugin.recoverCalls)
        watchdog.cancelWatchers()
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

@OptIn(ExperimentalCoroutinesApi::class)
abstract class EngineWatchdogFixture {
    protected fun TestScope.watchdog(
        scope: CoroutineScope = backgroundScope,
        healthMonitor: HealthMonitor = HealthMonitor(),
        plugins: Set<EnginePlugin> = emptySet(),
        chain: ChainOrchestrator = mockk(relaxed = true),
        notificationFactory: OzeroNotificationFactory = mockk(relaxed = true),
        controller: TunnelController,
        tunFd: ParcelFileDescriptor?,
        lockdownFd: ParcelFileDescriptor? = null,
        statsJob: Job? = null,
        killswitch: Boolean,
        stopping: Boolean = false,
        stopCount: AtomicReference<Int> = AtomicReference(0),
        tunnelGateway: HevTunnelGateway = mockk(relaxed = true),
        retry: (EngineId) -> Boolean = { false },
    ): EngineWatchdogCoordinator {
        coEvery { chain.stop() } returns Unit
        every { notificationFactory.notifyStats(any()) } returns Unit
        return EngineWatchdogCoordinator(
            scope = scope,
            healthMonitor = healthMonitor,
            enginePlugins = plugins,
            tunnelController = controller,
            chainOrchestrator = chain,
            tunnelGateway = tunnelGateway,
            notificationFactory = notificationFactory,
            tunFdRef = AtomicReference(tunFd),
            lockdownStartupFdRef = AtomicReference(lockdownFd),
            statsJobRef = AtomicReference(statsJob),
            stopping = AtomicBoolean(stopping),
            starting = AtomicBoolean(true),
            killswitchProvider = { killswitch },
            stopVpnRequest = { stopCount.updateAndGet { it + 1 } },
            retryConfirmedFailure = retry,
        )
    }

    @Suppress("UNCHECKED_CAST")
    protected fun EngineWatchdogCoordinator.currentJob(fieldName: String): Job {
        val field = EngineWatchdogCoordinator::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        return (field.get(this) as AtomicReference<Job?>).get()!!
    }

    protected fun connectedController(engineId: EngineId): TunnelController = TunnelController().apply {
        onProbing(engineId)
        onConnecting(engineId)
        onEngineStarted(engineId, socksPort = 1080)
    }

    protected fun stagnantController(engineId: EngineId): TunnelController {
        var clock = 1_000L
        return TunnelController(StatsStagnationMonitor(nowMs = { clock })).apply {
            onProbing(engineId)
            onConnecting(engineId)
            onEngineStarted(engineId, socksPort = 1080)
            updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 1))
            clock += StatsStagnationMonitor.STAGNATION_THRESHOLD_MS
            updateStats(stats(txBytes = 100, rxBytes = 100, timestampMs = 2))
        }
    }

    protected fun TestScope.degradingHealthMonitor(): HealthMonitor = HealthMonitor(
        intervalMs = 1,
        failuresBeforeDegraded = 1,
        dispatcher = StandardTestDispatcher(testScheduler),
        probe = { _, _, _ -> error("down") },
    )

    protected fun stats(txBytes: Long, rxBytes: Long, timestampMs: Long): TunnelStats = TunnelStats(
        txPackets = txBytes,
        txBytes = txBytes,
        rxPackets = rxBytes,
        rxBytes = rxBytes,
        timestampMs = timestampMs,
    )

    protected class FakeWatchdogPlugin(
        override val id: EngineId = EngineId.WARP,
        private val stats: List<EngineStats> = listOf(EngineStats(activeConnections = 0)),
        private val recoverResults: List<EnginePlugin.RecoverResult> = emptyList(),
        private val policy: EnginePlugin.PeerWatchdogPolicy = EnginePlugin.PeerWatchdogPolicy(),
        private val recoverThrows: Boolean = false,
        private val statsThrows: Boolean = false,
        private val probeResults: List<ProbeResult> = listOf(ProbeResult.Success(1)),
        private val probeThrows: Boolean = false,
    ) : EnginePlugin {
        override val capabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
        )
        var recoverCalls = 0
            private set
        var probeCalls = 0
            private set
        private var statsCalls = 0

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult =
            StartResult.Success(1080)

        override suspend fun stop() = Unit
        override suspend fun probe(): ProbeResult {
            probeCalls++
            if (probeThrows) error("probe down")
            val index = (probeCalls - 1).coerceAtMost(probeResults.lastIndex)
            return probeResults[index]
        }

        override fun peerWatchdogPolicy(): EnginePlugin.PeerWatchdogPolicy = policy

        override fun stats(): Flow<EngineStats> {
            if (statsThrows) error("stats down")
            val index = statsCalls.coerceAtMost(stats.lastIndex)
            statsCalls++
            return flowOf(stats[index])
        }

        override suspend fun recover(): EnginePlugin.RecoverResult {
            recoverCalls++
            if (recoverThrows) error("recover down")
            val index = (recoverCalls - 1).coerceAtMost(recoverResults.lastIndex)
            return recoverResults.getOrElse(index) { EnginePlugin.RecoverResult.Success }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogRouteProbeTest : EngineWatchdogFixture() {


    @Test
    fun `health degraded with killswitch and tun enters killswitch mode`() = runTest {
        val health = degradingHealthMonitor()
        val chain = mockk<ChainOrchestrator>(relaxed = true)
        val notification = mockk<OzeroNotificationFactory>(relaxed = true)
        val statsJob = Job()
        val controller = connectedController(EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            chain = chain,
            notificationFactory = notification,
            controller = controller,
            tunFd = mockk(relaxed = true),
            statsJob = statsJob,
            killswitch = true,
        )

        try {
            watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
            health.start(1080)
            advanceTimeBy(1)
            runCurrent()

            assertTrue(controller.killswitchActive.value)
            assertTrue(statsJob.isCancelled)
            verify(exactly = 1) { notification.notifyStats(any()) }
        } finally {
            watchdog.cancelWatchers()
            health.shutdown()
        }
    }

    @Test
    fun `degraded health without killswitch keeps connection`() = runTest {
        val health = degradingHealthMonitor()
        val stopCount = AtomicReference(0)
        val controller = connectedController(EngineId.BYEDPI)
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = false,
            stopCount = stopCount,
        )

        try {
            watchdog.startHealthKillswitchWatcher(EngineId.BYEDPI)
            health.start(1080)
            advanceTimeBy(1)
            runCurrent()

            assertFalse(controller.killswitchActive.value)
            assertEquals(0, stopCount.get())
            assertIs<TunnelState.Connected>(controller.state.value)
        } finally {
            watchdog.cancelWatchers()
            health.shutdown()
        }
    }

    @Test
    fun `cancelWatchers cancels health peer and stagnation jobs`() = runTest {
        val health = degradingHealthMonitor()
        val plugin = FakeWatchdogPlugin()
        val watchdog = watchdog(
            scope = backgroundScope,
            healthMonitor = health,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startHealthKillswitchWatcher(plugin.id)
            watchdog.startPeerWatchdog(plugin.id)
            watchdog.startRoutedProbeWatchdog(plugin.id)
            watchdog.startStagnationWatchdog(plugin.id)
            watchdog.cancelWatchers()
            health.start(1080)
            advanceTimeBy(1)
            runCurrent()
            advanceTimeBy(EngineWatchdogCoordinator.PEER_WATCHDOG_POLL_MS)
            runCurrent()

            assertEquals(0, plugin.recoverCalls)
            assertEquals(0, plugin.probeCalls)
        } finally {
            watchdog.cancelWatchers()
            health.shutdown()
        }
    }

    @Test
    fun `binder and routed probe failures claim a single retry per connected session`() = runTest {
        val plugin = FakeWatchdogPlugin(
            id = EngineId.SINGBOX,
            probeResults = List(3) { ProbeResult.Failure("offline") },
        )
        val controller = connectedController(plugin.id)
        val claims = mutableListOf<EngineId>()
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            plugins = setOf(plugin),
            controller = controller,
            tunFd = null,
            killswitch = false,
            stopCount = stops,
            retry = { claims.add(it) },
        )
        watchdog.startRoutedProbeWatchdog(plugin.id)
        assertTrue(watchdog.handleEngineFailure(plugin.id, "binder-died"))
        advanceTimeBy(3 * EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
        runCurrent()
        assertEquals(3, plugin.probeCalls)
        assertEquals(listOf(plugin.id), claims)
        assertEquals(0, stops.get())

        controller.reset()
        controller.onProbing(plugin.id)
        controller.onConnecting(plugin.id)
        controller.onEngineStarted(plugin.id, socksPort = 1080)
        assertTrue(watchdog.handleEngineFailure(plugin.id, "binder-died"))
        assertEquals(listOf(plugin.id, plugin.id), claims)
    }

    @Test
    fun `binder death cannot retry an unprotected killswitch connection`() = runTest {
        val controller = connectedController(EngineId.SINGBOX)
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            controller = controller,
            tunFd = null,
            killswitch = true,
            stopCount = stops,
            retry = { error("must retain a blocking TUN before retry") },
        )

        assertFalse(watchdog.handleEngineFailure(EngineId.SINGBOX, "binder-died"))
        assertEquals(1, stops.get())
        assertIs<TunnelState.Failed>(controller.state.value)
    }

    @Test
    fun `routed probe watchdog enters killswitch after consecutive failures`() = runTest {
        val plugin = FakeWatchdogPlugin(
            id = EngineId.SINGBOX,
            probeResults = List(3) { ProbeResult.Failure("offline") },
        )
        val controller = connectedController(plugin.id)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startRoutedProbeWatchdog(plugin.id)
            repeat(3) {
                advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
                runCurrent()
            }

            assertEquals(3, plugin.probeCalls)
            assertTrue(controller.killswitchActive.value)
        } finally {
            watchdog.cancelWatchers()
        }
    }

    @Test
    fun `routed probe watchdog resets failure count after success`() = runTest {
        val plugin = FakeWatchdogPlugin(
            id = EngineId.SINGBOX,
            probeResults = listOf(
                ProbeResult.Failure("first"),
                ProbeResult.Success(1),
                ProbeResult.Failure("second"),
                ProbeResult.Failure("third"),
            ),
        )
        val controller = connectedController(plugin.id)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startRoutedProbeWatchdog(plugin.id)
            repeat(4) {
                advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
                runCurrent()
            }

            assertEquals(4, plugin.probeCalls)
            assertFalse(controller.killswitchActive.value)
        } finally {
            watchdog.cancelWatchers()
        }
    }

    @Test
    fun `routed probe watchdog treats thrown probes as failures`() = runTest {
        val plugin = FakeWatchdogPlugin(id = EngineId.SINGBOX, probeThrows = true)
        val stopCount = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = false,
            stopCount = stopCount,
        )

        try {
            watchdog.startRoutedProbeWatchdog(plugin.id)
            repeat(3) {
                advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
                runCurrent()
            }

            assertEquals(3, plugin.probeCalls)
            assertEquals(1, stopCount.get())
        } finally {
            watchdog.cancelWatchers()
        }
    }

    @Test
    fun `cancelling routed probe after two failures never stops a healthy replacement session`() = runTest {
        val plugin = mockk<EnginePlugin>(relaxed = true)
        every { plugin.id } returns EngineId.MASQUE
        var calls = 0
        coEvery { plugin.probe() } coAnswers {
            if (++calls < 3) ProbeResult.Failure("offline") else awaitCancellation()
        }
        val controller = connectedController(EngineId.MASQUE)
        val stops = AtomicReference(0)
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = controller,
            tunFd = mockk(relaxed = true),
            killswitch = false,
            stopCount = stops,
        )
        try {
            watchdog.startRoutedProbeWatchdog(plugin.id)
            repeat(3) {
                advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
                runCurrent()
            }
            assertEquals(3, calls)
            watchdog.cancelWatchers()
            runCurrent()
            assertEquals(0, stops.get())
            assertIs<TunnelState.Connected>(controller.state.value)
        } finally {
            watchdog.cancelWatchers()
        }
    }

    @Test
    fun `routed probe watchdog with missing plugin is no-op`() = runTest {
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = emptySet(),
            controller = connectedController(EngineId.SINGBOX),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        watchdog.startRoutedProbeWatchdog(EngineId.SINGBOX)
        advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
        runCurrent()

        watchdog.cancelWatchers()
    }

    @Test
    fun `starting routed probe watchdog again cancels previous watcher`() = runTest {
        val plugin = FakeWatchdogPlugin(
            id = EngineId.SINGBOX,
            probeResults = listOf(ProbeResult.Success(1)),
        )
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = connectedController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startRoutedProbeWatchdog(plugin.id)
            watchdog.startRoutedProbeWatchdog(plugin.id)
            advanceTimeBy(EngineWatchdogCoordinator.ROUTED_PROBE_WATCHDOG_POLL_MS)
            runCurrent()

            assertEquals(1, plugin.probeCalls)
        } finally {
            watchdog.cancelWatchers()
        }
    }
}
