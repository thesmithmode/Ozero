package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class DesktopSingboxAutomaticRetryTest {
    @Test
    fun `route conflict and denied authorization preserve the failure without trying another candidate`() {
        for (code in listOf("ROUTE_CONFLICT", "POLKIT_CANCELLED")) {
            val failure = DesktopEngineStartOutcome.Failed(true, "failure for $code", errorCode = code)
            val attempted = mutableListOf<Int>()
            val result = startSingboxAutomaticCandidates(listOf(1, 2), { false }) { candidate ->
                attempted += candidate
                CompletableFuture.completedFuture(if (candidate == 1) failure else DesktopEngineStartOutcome.Started)
            }.join()
            assertEquals(failure, result)
            assertEquals(listOf(1), attempted)
        }
    }

    @Test
    fun `clean failure tries the next candidate in order`() {
        val attempted = mutableListOf<Int>()
        val result = startSingboxAutomaticCandidates(listOf(1, 2), { false }) { candidate ->
            attempted += candidate
            CompletableFuture.completedFuture(
                if (candidate == 1) {
                    DesktopEngineStartOutcome.Failed(true, "failed")
                } else {
                    DesktopEngineStartOutcome.Started
                },
            )
        }.join()
        assertEquals(DesktopEngineStartOutcome.Started, result)
        assertEquals(listOf(1, 2), attempted)
    }

    @Test
    fun `unclean failure and cancellation do not start another candidate`() {
        val unclean = DesktopEngineStartOutcome.Failed(false, "failed")
        val changed = DesktopEngineStartOutcome.Failed(
            true, "changed", reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
        )
        for (
        outcome in listOf(
            unclean, changed, DesktopEngineStartOutcome.Cancelled, DesktopEngineStartOutcome.Rejected,
        )
        ) {
            val attempted = mutableListOf<Int>()
            val result = startSingboxAutomaticCandidates(listOf(1, 2), { false }) { candidate ->
                attempted += candidate
                CompletableFuture.completedFuture(outcome)
            }.join()
            assertEquals(outcome, result)
            assertEquals(listOf(1), attempted)
        }
    }

    @Test
    fun `cancellation between candidates stops the sequence`() {
        var cancelled = false
        val attempted = mutableListOf<Int>()
        val result = startSingboxAutomaticCandidates(listOf(1, 2), { cancelled }) { candidate ->
            attempted += candidate
            cancelled = true
            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(true, "failed"))
        }.join()
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(listOf(1), attempted)
    }

    @Test
    fun `cancellation never masks incomplete cleanup`() {
        val failure = DesktopEngineStartOutcome.Failed(false, "failed")
        var cancelled = false
        val result = startSingboxAutomaticCandidates(listOf(1, 2), { cancelled }) {
            cancelled = true
            CompletableFuture.completedFuture(failure)
        }.join()
        assertEquals(failure, result)
    }

    @Test
    fun `consumed protection lease prevents retry`() {
        val attempted = mutableListOf<Int>()
        val failure = DesktopEngineStartOutcome.Failed(true, "failed")
        val result = startSingboxAutomaticCandidates(listOf(1, 2), { false }, { false }) { candidate ->
            attempted += candidate
            CompletableFuture.completedFuture(failure)
        }.join()
        assertEquals(failure, result)
        assertEquals(listOf(1), attempted)
    }

    @Test
    fun `cancelled owner cannot register a candidate start`() {
        val owner = DesktopEngineSwitch.Cancellation("SINGBOX")
        owner.cancel()
        var starts = 0
        val result = startOwnedSingboxCandidate(owner) {
            starts++
            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started)
        }.join()
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertEquals(0, starts)
    }
}
