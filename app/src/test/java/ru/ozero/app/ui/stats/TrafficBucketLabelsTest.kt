package ru.ozero.app.ui.stats

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class TrafficBucketLabelsTest {
    @Test
    fun hourlyAndDailyAxesLabelTheActualRightmostBucket() {
        val hour = 3_600_000L
        val hours = List(25) { 1_700_000_000_000L + it * hour }
        val days = List(7) { hours.first() + it * 24 * hour }
        val expectedHours = labels(hours, listOf(0, 6, 12, 18, 24), "HH:mm")
        assertEquals(expectedHours, buildBucketLabels(hours, TrafficTimeframe.DAY))
        val expectedDays = labels(days, listOf(0, 1, 3, 4, 6), "dd.MM")
        assertEquals(expectedDays, buildBucketLabels(days, TrafficTimeframe.WEEK))
    }

    @Test
    fun shortAndEmptyHistoriesDoNotInventTicks() {
        val months = listOf(1_700_000_000_000L, 1_703_000_000_000L, 1_706_000_000_000L)
        for (count in 0..months.size) {
            val history = months.take(count)
            val expected = labels(history, history.indices.toList(), "MM.yy")
            assertEquals(expected, buildBucketLabels(history, TrafficTimeframe.ALL))
        }
    }

    private fun labels(buckets: List<Long>, positions: List<Int>, pattern: String): List<String> {
        val format = SimpleDateFormat(pattern, Locale.getDefault())
        return positions.map { format.format(Date(buckets[it])) }
    }
}
