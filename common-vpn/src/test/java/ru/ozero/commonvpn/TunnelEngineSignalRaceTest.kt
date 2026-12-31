package ru.ozero.commonvpn

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId

class TunnelEngineSignalRaceTest {
    @Test
    fun lateStartCannotConnectTheEngineWhoseConnectionAttemptReplacedIt() {
        replacementRetainsOwnership { onEngineStarted(EngineId.BYEDPI, 1080) }
    }

    @Test
    fun lateFailureCannotFailTheEngineWhoseConnectionAttemptReplacedIt() {
        replacementRetainsOwnership { onEngineDied(EngineId.BYEDPI, "previous engine exited") }
    }

    private fun replacementRetainsOwnership(oldSignal: TunnelController.() -> Unit) {
        val controller = TunnelController()
        controller.onProbing(EngineId.BYEDPI)
        controller.onConnecting(EngineId.BYEDPI)
        val thread = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task).also(thread::set) }
        // Only hold the real lifecycle monitor to control scheduling. All state changes use public events.
        val lock = requireNotNull(
            TunnelController::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(controller),
        )
        try {
            val pending = synchronized(lock) {
                val old = executor.submit { controller.oldSignal() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!blockedInController(thread.get()) && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue(blockedInController(thread.get()), "the old callback must be waiting on the lifecycle lock")
                controller.reset()
                controller.onProbing(EngineId.FPTN)
                controller.onConnecting(EngineId.FPTN)
                old
            }
            pending.get(5, TimeUnit.SECONDS)
            assertEquals(TunnelState.Connecting(EngineId.FPTN), controller.state.value)
            assertNull(controller.connectedSession.value)
            controller.onEngineStarted(EngineId.FPTN, 2080)
            assertEquals(TunnelState.Connected(EngineId.FPTN, 2080), controller.state.value)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun blockedInController(worker: Thread?): Boolean =
        worker?.state == Thread.State.BLOCKED &&
            worker.stackTrace.any { it.className == TunnelController::class.java.name }
}
