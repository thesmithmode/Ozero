package ru.ozero.app.warp

import android.app.Service
import android.content.Intent
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.verify
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.WarpEngineServiceActions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WarpServiceShutdownTest {
    @Test
    fun onlyStopCommandsDisconnectAndDestructionRequestShutdown() {
        mockkConstructor(WarpRuntimeShutdownCoordinator::class) {
            justRun { anyConstructed<WarpRuntimeShutdownCoordinator>().request() }
            val service = WarpEngineService()
            val stop = mockk<Intent> { every { action } returns WarpEngineServiceActions.STOP_SESSION }
            assertSame(service.onBind(stop), service.onBind(stop))
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
            verify(exactly = 0) { anyConstructed<WarpRuntimeShutdownCoordinator>().request() }

            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stop, 0, 2))
            verify(exactly = 1) { anyConstructed<WarpRuntimeShutdownCoordinator>().request() }
            assertFalse(service.onUnbind(stop))
            verify(exactly = 2) { anyConstructed<WarpRuntimeShutdownCoordinator>().request() }
            service.onDestroy()
            verify(exactly = 3) { anyConstructed<WarpRuntimeShutdownCoordinator>().request() }
        }
    }

    @Test
    fun watchdogCanTerminateWhileDaemonCleanupIsBlocked() {
        val cleaning = CountDownLatch(1)
        val terminated = CountDownLatch(1)
        val attempts = AtomicInteger()
        lateinit var cleanup: Thread
        lateinit var watchdog: Thread
        val coordinator = WarpRuntimeShutdownCoordinator(
            cleanup = {
                cleanup = Thread.currentThread()
                cleaning.countDown()
                terminated.await(5, TimeUnit.SECONDS)
                false
            },
            terminateProcess = {
                attempts.incrementAndGet()
                terminated.countDown()
            },
            waitForTimeout = {
                watchdog = Thread.currentThread()
                cleaning.await(5, TimeUnit.SECONDS)
            },
        )

        coordinator.request()
        coordinator.request()
        assertTrue(terminated.await(5, TimeUnit.SECONDS))
        cleanup.join(5_000)
        watchdog.join(5_000)
        assertFalse(cleanup.isAlive || watchdog.isAlive)
        assertTrue(cleanup.isDaemon && watchdog.isDaemon)
        assertEquals("warp-runtime-watchdog", watchdog.name)
        assertEquals("warp-runtime-cleanup", cleanup.name)
        assertEquals(1, attempts.get())
    }
}
