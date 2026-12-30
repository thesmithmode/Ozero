package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogStagnationTest : EngineWatchdogFixture() {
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
    fun `stagnation watchdog retries after recover exception and grace period`() = runTest {
        val plugin = object : EnginePlugin by FakeWatchdogPlugin() {
            var recoverCalls = 0

            override suspend fun recover(): EnginePlugin.RecoverResult {
                recoverCalls++
                if (recoverCalls == 1) throw IllegalStateException("first recovery failed")
                return EnginePlugin.RecoverResult.Success
            }
        }
        val watchdog = watchdog(
            scope = backgroundScope,
            plugins = setOf(plugin),
            controller = stagnantController(plugin.id),
            tunFd = mockk(relaxed = true),
            killswitch = true,
        )

        try {
            watchdog.startStagnationWatchdog(plugin.id)
            runCurrent()
            val firstRecovery = EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS -
                EngineWatchdogCoordinator.STAGNATION_POLL_MS
            advanceTimeBy(firstRecovery - 1)
            runCurrent()
            assertEquals(0, plugin.recoverCalls)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, plugin.recoverCalls)

            val retryDelay = EngineWatchdogCoordinator.STAGNATION_RECOVER_GRACE_MS +
                EngineWatchdogCoordinator.STAGNATION_RECOVER_THRESHOLD_MS
            advanceTimeBy(retryDelay - 1)
            runCurrent()
            assertEquals(1, plugin.recoverCalls)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, plugin.recoverCalls)
        } finally {
            watchdog.cancelWatchers()
        }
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
}
