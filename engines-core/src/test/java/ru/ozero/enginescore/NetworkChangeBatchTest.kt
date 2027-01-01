package ru.ozero.enginescore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkChangeBatchTest {
    @Test
    fun closeDropsPendingRefreshAndRejectsLaterEvents() = runTest {
        var refreshes = 0
        val batch = NetworkChangeBatch(backgroundScope) { refreshes++ }
        assertTrue(batch.offer())
        runCurrent()
        advanceTimeBy(100)
        assertEquals(0, refreshes)

        batch.close()
        assertFalse(batch.offer())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, refreshes)
    }

    @Test
    fun noisySourceCannotDelayRefreshForever() = runTest {
        val refreshTimes = mutableListOf<Long>()
        val batch = NetworkChangeBatch(backgroundScope) { refreshTimes += currentTime }
        try {
            repeat(6) {
                assertTrue(batch.offer())
                runCurrent()
                advanceTimeBy(100)
            }
            assertTrue(refreshTimes.isEmpty())
            runCurrent()
            assertEquals(listOf(600L), refreshTimes)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(600L), refreshTimes)
        } finally {
            batch.close()
        }
    }

    @Test
    fun changesDuringFailedRefreshTriggerOnlyOneFollowUp() = runTest {
        val releaseFirst = CompletableDeferred<Unit>()
        var refreshes = 0
        val batch = NetworkChangeBatch(backgroundScope) {
            if (++refreshes == 1) {
                releaseFirst.await()
                error("network became unavailable")
            }
        }
        try {
            assertTrue(batch.offer())
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            assertEquals(1, refreshes)

            repeat(3) { assertTrue(batch.offer()) }
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, refreshes)
            releaseFirst.complete(Unit)
            runCurrent()
            advanceTimeBy(149)
            runCurrent()
            assertEquals(1, refreshes)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, refreshes)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, refreshes)
        } finally {
            batch.close()
        }
    }
}
