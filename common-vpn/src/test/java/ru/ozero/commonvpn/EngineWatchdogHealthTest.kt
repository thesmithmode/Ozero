package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogHealthTest : EngineWatchdogFixture() {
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
}
