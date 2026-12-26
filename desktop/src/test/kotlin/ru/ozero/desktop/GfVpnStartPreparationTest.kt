package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class GfVpnStartPreparationTest {
    @Test
    fun `cancelling preparation interrupts its worker and prevents policy start`() {
        val switch = DesktopEngineSwitch()
        val attempt = requireNotNull(switch.registerCancellation("GFVPN"))
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val started = AtomicBoolean(false)
        val result = prepareGfVpnStart(
            attempt = attempt,
            prepare = {
                entered.countDown()
                try {
                    CountDownLatch(1).await()
                    Result.success(Unit)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    interrupted.countDown()
                    Result.failure(failure)
                }
            },
            start = {
                started.set(true)
                CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
            },
            failure = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected) },
        )
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(true, switch.cancelAttempt("GFVPN"))
        assertTrue(interrupted.await(5, TimeUnit.SECONDS))
        assertEquals(DesktopEngineStartOutcome.Cancelled, result.get(5, TimeUnit.SECONDS))
        assertFalse(started.get())
        assertTrue(attempt.cancelledStartupCleaned)
    }

    @Test
    fun `cancellation before worker registration skips preparation`() {
        val attempt = DesktopEngineSwitch.Cancellation("GFVPN")
        assertTrue(attempt.cancel())
        val prepared = AtomicBoolean(false)
        val result = prepareGfVpnStart(
            attempt = attempt,
            prepare = {
                prepared.set(true)
                Result.success(Unit)
            },
            start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
            failure = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected) },
        )
        assertEquals(DesktopEngineStartOutcome.Cancelled, result.get(5, TimeUnit.SECONDS))
        assertFalse(prepared.get())
        assertTrue(attempt.cancelledStartupCleaned)
    }

    @Test
    fun `an unknown cancellation after policy registration does not prove gfVPN cleanup`() {
        val attempt = DesktopEngineSwitch.Cancellation("GFVPN")
        val result = prepareGfVpnStart(
            attempt = attempt,
            prepare = { Result.success(Unit) },
            start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled) },
            failure = { error("Preparation must succeed") },
        )
        assertEquals(DesktopEngineStartOutcome.Cancelled, result.get(5, TimeUnit.SECONDS))
        assertFalse(attempt.cancelledStartupCleaned)
    }
}
