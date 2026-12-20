package ru.ozero.desktop.settings

import ru.ozero.app.ui.components.chartNiceMax
import ru.ozero.app.ui.components.chartTimeAgo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopLiveTrafficMatrixTest {
    @Test
    fun `chart buckets average samples in range and ignore samples outside the visible window`() {
        val buckets = bucketizeTimeAligned(
            samples = listOf(
                DesktopSpeedSample(0L, 500f, 50f),
                DesktopSpeedSample(1_000L, 2f, 4f),
                DesktopSpeedSample(1_500L, 6f, 8f),
                DesktopSpeedSample(2_000L, 10f, 12f),
                DesktopSpeedSample(4_000L, 900f, 900f),
            ),
            windowMs = 4_000L,
            bucketCount = 4,
        )

        assertEquals(listOf(4f to 6f, 10f to 12f, 0f to 0f, 900f to 900f), buckets)
    }

    @Test
    fun `chart nice maximum uses canonical levels or a small fallback margin`() {
        val cases = listOf(
            0f to 10_240f,
            -1f to 10_240f,
            1_000f to 1_024f,
            1_030f to 1_030f * 1.05f,
        )

        cases.forEach { (input, expected) -> assertEquals(expected, chartNiceMax(input), input.toString()) }
        assertTrue(chartNiceMax(Float.NaN).isNaN())
    }

    @Test
    fun `traffic formatters cover unit limits signs and duration boundaries`() {
        val totalCases = listOf(
            1L to "1 B",
            -1L to "-1 B",
            1_024L to "1.0 KB",
            1_099_511_627_776L to "1.0 TB",
            Long.MIN_VALUE to "-8388608.0 TB",
        )
        totalCases.forEach { (input, expected) -> assertEquals(expected, formatTrafficTotal(input)) }

        val speedCases = listOf(
            -1.0 to "0 B/s",
            1.0 to "1 B/s",
            1_024.0 to "1.0 KB/s",
            1_099_511_627_776.0 to "1.0 TB/s",
        )
        speedCases.forEach { (input, expected) -> assertEquals(expected, formatTrafficSpeed(input)) }

        val durationCases = listOf(
            -1L to "00:00",
            999L to "00:00",
            60_000L to "01:00",
            3_600_000L to "1:00:00",
        )
        durationCases.forEach { (input, expected) -> assertEquals(expected, formatSessionDuration(input)) }
    }

    @Test
    fun `chart time labels switch units at minute and hour boundaries`() {
        val cases = listOf(0 to "-0s", 59 to "-59s", 60 to "-1m", 3_599 to "-59m", 3_600 to "-1h")
        cases.forEach { (seconds, expected) -> assertEquals(expected, chartTimeAgo(seconds)) }
    }
}
