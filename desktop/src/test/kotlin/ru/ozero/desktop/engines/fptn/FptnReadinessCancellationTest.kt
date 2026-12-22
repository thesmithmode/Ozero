package ru.ozero.desktop.engines.fptn

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FptnReadinessCancellationTest {
    @Test
    fun `cancellation releases a blocked readiness worker without waiting for the startup deadline`() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Throwable?> {
                try {
                    awaitFptnEvent(180, TimeUnit.SECONDS, cancelled::get) {
                        entered.countDown()
                        try {
                            CountDownLatch(1).await()
                        } finally {
                            released.countDown()
                        }
                    }
                    null
                } catch (failure: Throwable) {
                    failure
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            cancelled.set(true)
            assertTrue(result.get(2, TimeUnit.SECONDS) is CancellationException)
            assertTrue(released.await(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `readiness deadline remains distinct from reader failure and cancellation`() {
        val failure = IllegalStateException("reader failed")
        assertSame(
            failure,
            assertThrows(IllegalStateException::class.java) {
                awaitFptnEvent<Unit>(1, TimeUnit.SECONDS) { throw failure }
            },
        )
        assertThrows(TimeoutException::class.java) {
            awaitFptnEvent(30, TimeUnit.MILLISECONDS) { CountDownLatch(1).await() }
        }
        assertFalse(Thread.currentThread().isInterrupted)
    }
}
