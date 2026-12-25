package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport

class WindowsWarpProbeWorkerTest {
    private fun available() = DesktopWarpRuntimeSupport(
        state = DesktopWarpRuntimeState.CONNECT_READY,
        platform = DesktopWarpPlatform.WINDOWS_X64,
        missingRequirements = emptyList(),
        connectionUnavailableReason = "",
    )

    @Test
    fun `timed out health check does not start another probe or interrupt the lease`() {
        val worker = WindowsWarpProbeWorker(timeoutMillis = 1_000)
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val probe = {
            calls.incrementAndGet()
            started.countDown()
            try {
                release.await(10, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted.set(true)
            }
            available()
        }
        try {
            val timedOut = worker.inspect(probe)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT in timedOut.missingRequirements)
            val busy = worker.inspect(probe)
            assertTrue(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_BUSY in busy.missingRequirements)
            assertEquals(1, calls.get())
            assertEquals(false, interrupted.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `cancelling the waiter leaves the service operation alone and restores interruption`() {
        val worker = WindowsWarpProbeWorker(timeoutMillis = 10_000)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerInterrupted = AtomicBoolean(false)
        val waiterInterrupted = AtomicBoolean(false)
        val result = AtomicReference<DesktopWarpRuntimeSupport>()
        val waiter = Thread {
            result.set(
                worker.inspect {
                    started.countDown()
                    try {
                        release.await(10, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        workerInterrupted.set(true)
                    }
                    available()
                },
            )
            waiterInterrupted.set(Thread.currentThread().isInterrupted)
        }.apply { isDaemon = true }
        try {
            waiter.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            waiter.interrupt()
            waiter.join(2_000)
            assertTrue(!waiter.isAlive)
            assertTrue(waiterInterrupted.get())
            assertTrue(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT in result.get().missingRequirements)
            assertEquals(false, workerInterrupted.get())
            val busy = worker.inspect { available() }
            assertTrue(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_BUSY in busy.missingRequirements)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `coroutine cancellation stops waiting without cancelling the active service operation`() = runBlocking {
        val worker = WindowsWarpProbeWorker(timeoutMillis = 10_000)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val probeInterrupted = AtomicBoolean(false)
        val waiter = launch(Dispatchers.IO) {
            runInterruptible {
                worker.inspect {
                    started.countDown()
                    try {
                        release.await(10, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        probeInterrupted.set(true)
                    }
                    available()
                }
            }
        }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            withTimeout(2_000) { waiter.cancelAndJoin() }
            assertEquals(false, probeInterrupted.get())
            val busy = worker.inspect { available() }
            assertTrue(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_BUSY in busy.missingRequirements)
        } finally {
            release.countDown()
        }
    }
}
