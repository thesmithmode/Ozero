package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopStartupOwnershipMatrixTest {
    @Test
    fun `cancelled preparation closes every target in reverse order even after a failure`() {
        val cancelled = DesktopEngineSwitch.Cancellation("WARP").apply { cancel() }
        val closed = mutableListOf<Int>()
        val targets = (1..3).map { index ->
            AutoCloseable {
                closed += index
                if (index == 2) throw IOException("close failed")
            }
        }
        val outcome = startPreparedDesktopTargets(cancelled, targets) {
            error("Cancelled preparation must not start")
        }.join()
        assertEquals(listOf(3, 2, 1), closed)
        assertTrue(outcome is DesktopEngineStartOutcome.Failed)
        assertFalse((outcome as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }

    @Test
    fun `rejected asynchronous start releases targets and checks outstanding cleanup`() {
        val pending = CompletableFuture<DesktopProxyConnection.StartOutcome>()
        val closed = mutableListOf<Int>()
        var cleanupChecks = 0
        val targets = (1..2).map { index -> AutoCloseable { closed += index } }
        val result = startPreparedDesktopTargets(
            DesktopEngineSwitch.Cancellation("FPTN"),
            targets,
            cleanupComplete = {
                cleanupChecks++
                false
            },
        ) { pending }
        assertFalse(result.isDone)
        assertTrue(closed.isEmpty())
        pending.complete(DesktopProxyConnection.StartOutcome.Rejected)
        val outcome = result.join()
        assertEquals(listOf(2, 1), closed)
        assertEquals(1, cleanupChecks)
        assertTrue(outcome is DesktopEngineStartOutcome.Failed)
        assertFalse((outcome as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }

    @Test
    fun `accepted and cancelled registered starts retain upstream cleanup ownership`() {
        for ((start, expected) in listOf(
            DesktopProxyConnection.StartOutcome.Started to DesktopEngineStartOutcome.Started,
            DesktopProxyConnection.StartOutcome.Cancelled to DesktopEngineStartOutcome.Cancelled,
        )) {
            var closes = 0
            val result = startPreparedDesktopTargets(
                cancellation = null,
                targets = listOf(AutoCloseable { closes++ }),
                cleanupComplete = { error("Cleanup belongs to the registered start") },
            ) { CompletableFuture.completedFuture(start) }.join()
            assertEquals(expected, result)
            assertEquals(0, closes)
        }
    }

    @Test
    fun `registered failures preserve cleanup status without closing transferred targets again`() {
        for (complete in listOf(false, true)) {
            var closes = 0
            val failure = DesktopProxyConnection.StartOutcome.Failed("startup failed", complete)
            val result = startPreparedDesktopTargets(
                cancellation = null,
                targets = listOf(AutoCloseable { closes++ }),
                cleanupComplete = { error("Cleanup belongs to the registered start") },
            ) { CompletableFuture.completedFuture(failure) }.join()
            assertEquals(DesktopEngineStartOutcome.Failed(complete, "startup failed"), result)
            assertEquals(0, closes)
        }
    }

    @Test
    fun `rejection with a failed close still closes the remaining targets`() {
        val closed = mutableListOf<Int>()
        val targets = (1..3).map { index ->
            AutoCloseable {
                closed += index
                if (index == 3) throw IOException("close failed")
            }
        }
        val result = startPreparedDesktopTargets(
            cancellation = null,
            targets = targets,
            cleanupComplete = { error("An unclosed target cannot be reported as cleaned") },
        ) { CompletableFuture.completedFuture(DesktopProxyConnection.StartOutcome.Rejected) }.join()
        assertEquals(listOf(3, 2, 1), closed)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }

    @Test
    fun `cancelling a switch during cleanup never starts its replacement`() = runBlocking {
        val switch = DesktopEngineSwitch()
        val owner = checkNotNull(switch.registerCancellation("WARP"))
        val stopping = CompletableDeferred<Unit>()
        var state = State.VERIFIED
        var starts = 0
        var runningCancels = 0
        val session = DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { error("No start is pending") },
            stop = {
                stopping.await()
                state = State.STOPPED
            },
        )
        val attempt = async(start = CoroutineStart.UNDISPATCHED) {
            switch.connect("WARP", listOf(session), owner) {
                starts++
                DesktopEngineStartOutcome.Started
            }
        }
        assertTrue(switch.cancelAttempt(owner) { runningCancels++ })
        assertFalse(switch.cancelAttempt(owner) { runningCancels++ })
        stopping.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Cancelled, attempt.await())
        assertEquals(0, starts)
        assertEquals(0, runningCancels)
        switch.releaseCancellation(owner)
    }

    @Test
    fun `stale owner cannot release cancel or publish over a replacement`() = runBlocking {
        val switch = DesktopEngineSwitch()
        val old = checkNotNull(switch.registerCancellation("WARP"))
        val first = switch.connect("WARP", emptyList(), old) {
            assertTrue(old.commit())
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, first)
        assertFalse(switch.cancelAttempt(old) { error("Committed owner cannot be cancelled") })
        switch.releaseCancellation(old)
        val replacement = checkNotNull(switch.registerCancellation("WARP"))
        val second = switch.connect("WARP", emptyList(), replacement) {
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, second)
        switch.releaseCancellation(old)
        assertFalse(switch.cancelAttempt(old) { error("Stale owner cannot cancel replacement") })
        switch.ifLatestAttempt(old) { error("Stale owner cannot publish") }
        var published = false
        switch.ifLatestAttempt(replacement) { published = true }
        assertTrue(published)
        assertTrue(switch.cancelAttempt(replacement) { })
        switch.ifLatestAttempt(replacement) { error("Cancelled owner cannot publish") }
        switch.releaseCancellation(replacement)
    }

    @Test
    fun `cancellation callback is replaced cleared and never invoked after commit`() {
        val owner = DesktopEngineSwitch.Cancellation("FPTN")
        var callbacks = 0
        assertTrue(owner.onCancel { callbacks += 10 })
        assertTrue(owner.onCancel { callbacks++ })
        owner.clearCancelCallback()
        assertTrue(owner.onCancel { callbacks += 2 })
        assertTrue(owner.cancel())
        assertFalse(owner.cancel())
        assertFalse(owner.onCancel { callbacks++ })
        assertEquals(2, callbacks)
        val committed = DesktopEngineSwitch.Cancellation("SINGBOX")
        assertTrue(committed.onCancel { error("Committed start cannot be cancelled") })
        assertTrue(committed.commit())
        assertFalse(committed.cancel())
        assertFalse(committed.onCancel { callbacks++ })
        var ran = false
        val result = committed.whileActive {
            ran = true
            true
        }
        assertNull(result)
        assertFalse(ran)
    }
}
