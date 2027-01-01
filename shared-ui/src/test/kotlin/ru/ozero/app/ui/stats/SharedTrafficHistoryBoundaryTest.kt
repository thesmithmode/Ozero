package ru.ozero.app.ui.stats

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SharedTrafficHistoryBoundaryTest {
    @Test
    fun `row leaves immediately after inclusive cutoff`() {
        val start = NOW - DAY + 50L
        assertEquals(NOW + 51, next(sequenceOf(start), NOW))
        assertEquals(NOW + 51, next(sequenceOf(start), NOW + 50))
        assertEquals(NOW + HOUR, next(sequenceOf(start), NOW + 51))
    }

    @Test
    fun `future row enters at its start and nearest boundary wins`() {
        assertEquals(NOW + 20, next(sequenceOf(NOW - DAY + 50, NOW + 20), NOW))
        assertEquals(NOW + 51, next(sequenceOf(NOW - DAY + 50, NOW + 20), NOW + 20))
        assertEquals(NOW + HOUR, next(sequenceOf(NOW + 2 * HOUR, NOW - DAY - 1), NOW))
    }

    @Test
    fun `empty window and distant rows keep the existing chart segment boundary`() {
        assertEquals(NOW + HOUR, next(emptySequence(), NOW))
        assertEquals(NOW + HOUR, next(sequenceOf(Long.MAX_VALUE, NOW), NOW))
        assertEquals(NOW + HOUR, next(emptySequence(), NOW + 1000))
    }

    private fun next(
        starts: Sequence<Long>,
        now: Long,
    ): Long = nextTrafficHistoryBoundary(starts, now, DAY, HOUR)

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
