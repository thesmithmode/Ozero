package ru.ozero.commonvpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class TunnelSwitchingOwnershipTest {
    @Test
    fun repeatedCommittedChoicesUpdateOnlyTheOriginatingHintAndRevertIt() {
        val controller = running(TunnelController())
        val owner = Any()
        controller.onManualSelectionCommitted(owner, EngineId.FPTN)
        assertEquals(EngineId.FPTN, controller.switching.value?.to)
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertEquals(EngineId.WARP, controller.switching.value?.to)
        controller.onManualSelectionCommitted(Any(), EngineId.BYEDPI)
        assertEquals(EngineId.WARP, controller.switching.value?.to)
        controller.onManualSelectionCommitted(owner, EngineId.BYEDPI)
        assertNull(controller.switching.value)
    }

    @Test
    fun coordinatorTakesOwnershipEvenIfItReassertsAnEqualTransition() {
        val controller = running(TunnelController())
        val owner = Any()
        controller.onManualSelectionCommitted(owner, EngineId.FPTN)
        controller.onSwitchingStarted(from = EngineId.BYEDPI, to = EngineId.FPTN)
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertEquals(EngineId.FPTN, controller.switching.value?.to)
        controller.onManualSelectionCommitted(owner, EngineId.BYEDPI)
        assertEquals(EngineId.FPTN, controller.switching.value?.to)
        controller.onSwitchingFinished("confirmed worker completed")
        assertNull(controller.switching.value)
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertEquals(EngineId.WARP, controller.switching.value?.to)
    }

    @Test
    fun replacingAnEqualHintRestartsTheTimeoutAndCannotBeClearedByItsPreviousOwner() = runTest {
        val timeout = 1_000L
        val controller = running(TunnelController(watchdogScope = backgroundScope, switchingTimeoutMs = timeout))
        val owner = Any()
        controller.onManualSelectionCommitted(owner, EngineId.FPTN)
        runCurrent()
        advanceTimeBy(400L)
        controller.onSwitchingStarted(from = EngineId.BYEDPI, to = EngineId.FPTN)
        controller.onManualSelectionCommitted(owner, EngineId.BYEDPI)
        runCurrent()
        advanceTimeBy(timeout - 400L + 1)
        runCurrent()
        assertNotNull(controller.switching.value)
        advanceTimeBy(400L)
        runCurrent()
        assertNull(controller.switching.value)
    }

    @Test
    fun alreadyAwakeWatchdogCannotClearTheEqualReplacementWhileWaitingForTheControllerLock() {
        val thread = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "switch-marker-watchdog-test").also(thread::set)
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val controller = running(TunnelController(watchdogScope = scope, switchingTimeoutMs = 1_000L))
        val owner = Any()
        val lock = requireNotNull(
            TunnelController::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(controller),
        )
        try {
            // Hold the actual monitor to let the expired coroutine reach synchronized(lock)
            // before the coordinator reasserts the identical pair. No internal state is modified.
            synchronized(lock) {
                controller.onManualSelectionCommitted(owner, EngineId.FPTN)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                fun oldWatchdogWaiting(): Boolean = thread.get()?.let { worker ->
                    worker.state == Thread.State.BLOCKED &&
                        worker.stackTrace.any {
                            it.className.startsWith(TunnelController::class.java.name)
                        }
                } == true
                while (!oldWatchdogWaiting() && System.nanoTime() < deadline) {
                    Thread.sleep(1)
                }
                assertTrue(oldWatchdogWaiting(), "expired watchdog must be queued on the actual controller lock")
                controller.onSwitchingStarted(from = EngineId.BYEDPI, to = EngineId.FPTN)
            }
            // The single worker must finish the expired continuation before this barrier.
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(EngineId.FPTN, controller.switching.value?.to)
            controller.onManualSelectionCommitted(owner, EngineId.BYEDPI)
            assertEquals(EngineId.FPTN, controller.switching.value?.to)
        } finally {
            scope.cancel()
            dispatcher.close()
        }
    }

    @Test
    fun resetDropsAnOldUiHintButRetainsAnAcceptedCoordinatorTransition() {
        val controller = running(TunnelController())
        controller.onManualSelectionCommitted(Any(), EngineId.FPTN)
        controller.reset()
        assertNull(controller.switching.value)
        running(controller)
        controller.onSwitchingStarted(from = EngineId.BYEDPI, to = EngineId.WARP)
        controller.reset()
        assertEquals(EngineId.WARP, controller.switching.value?.to)
    }

    private fun running(controller: TunnelController): TunnelController = controller.apply {
        onProbing(EngineId.BYEDPI)
        onConnecting(EngineId.BYEDPI)
        onEngineStarted(EngineId.BYEDPI, 1080)
    }
}
