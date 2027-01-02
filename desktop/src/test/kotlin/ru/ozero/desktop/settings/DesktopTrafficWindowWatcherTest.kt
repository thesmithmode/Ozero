package ru.ozero.desktop.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.stats.nextTrafficHistoryBoundary

@OptIn(ExperimentalCoroutinesApi::class)
internal class DesktopTrafficWindowWatcherTest {
    @Test
    fun repeatedWallSampleDoesNotTerminateWatching() = runTest {
        var wall = NOW
        val published = mutableListOf<Long>()
        val expiry = NOW + 5_000L
        val row = expiry - DAY - 1L
        val clock = DesktopTrafficWindowClock({ wall }, { delay(it) })
        backgroundScope.launch {
            watchTrafficWindowTime(
                NOW, clock, { nextTrafficHistoryBoundary(sequenceOf(row), it, DAY, HOUR) }, published::add,
            )
        }
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent() // The monotonic scheduler reached the deadline; the wall clock repeated NOW.
        assertEquals(emptyList<Long>(), published)
        wall = expiry
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(listOf(expiry), published)
    }

    @Test
    fun forwardWallJumpRefreshesWithinOneMinuteWithoutRecomposingOrdinaryPolls() = runTest {
        var wall = NOW
        val published = mutableListOf<Long>()
        val expiry = NOW + 10 * HOUR
        val row = expiry - YEAR - 1L
        val clock = DesktopTrafficWindowClock({ wall }, { delay(it) })
        backgroundScope.launch {
            watchTrafficWindowTime(
                NOW, clock, { nextTrafficHistoryBoundary(sequenceOf(row), it, YEAR, MONTH) }, published::add,
            )
        }
        runCurrent()
        wall += 60_000L
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(emptyList<Long>(), published)
        wall = expiry + 1L
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf(expiry + 1L), published)
    }

    @Test
    fun ordinaryExactExpiryRemainsExactAndAllDoesNotWait() = runTest {
        val expiry = NOW + 5_000L
        val row = expiry - DAY - 1L
        val published = mutableListOf<Long>()
        val clock = DesktopTrafficWindowClock({ NOW + testScheduler.currentTime }, { delay(it) })
        backgroundScope.launch {
            watchTrafficWindowTime(
                NOW, clock, { nextTrafficHistoryBoundary(sequenceOf(row), it, DAY, HOUR) }, published::add,
            )
        }
        runCurrent()
        advanceTimeBy(4_999L)
        assertEquals(emptyList<Long>(), published)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(expiry), published)
        var reads = 0
        val allClock = DesktopTrafficWindowClock({
            reads++
            NOW
        }, { error("Unexpected wait") })
        watchTrafficWindowTime(NOW, allClock, { null }, {})
        assertEquals(0, reads)
    }

    @Test
    fun backwardWallJumpRestoresEarlierWindow() = runTest {
        var wall = NOW
        val published = mutableListOf<Long>()
        val clock = DesktopTrafficWindowClock({ wall }, { delay(it) })
        backgroundScope.launch {
            watchTrafficWindowTime(
                NOW, clock, { nextTrafficHistoryBoundary(emptySequence(), it, DAY, HOUR) }, published::add,
            )
        }
        runCurrent()
        wall -= HOUR
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(listOf(NOW - HOUR), published)
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val MONTH = 30 * DAY
        const val YEAR = 365 * DAY
    }
}
