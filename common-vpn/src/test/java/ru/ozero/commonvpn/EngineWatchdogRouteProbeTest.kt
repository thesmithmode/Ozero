package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ProbeResult
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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
