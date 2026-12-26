package ru.ozero.desktop.settings

import ru.ozero.app.ui.components.chartAxisLabels
import ru.ozero.app.ui.components.chartNiceMax
import ru.ozero.app.ui.components.chartTimeAgo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopLiveTrafficTest {
    @Test
    fun `speed is derived from counter deltas and negative deltas restart the window`() {
        val history = DesktopSpeedHistory()
        val first = history.record(1_000, 0, 0)
        assertEquals(0.0, first.rxBps)
        assertEquals(1_000L, first.sessionStartMs)
        assertTrue(first.hasTrafficSample)
        assertFalse(first.hasSpeedSample)
        val second = history.record(2_000, 2_048, 1_024)
        assertEquals(2_048.0, second.rxBps)
        assertEquals(1_024.0, second.txBps)
        assertEquals(1, second.samples.size)
        assertTrue(second.hasSpeedSample)
        val reset = history.record(3_000, 10, 10)
        assertEquals(0.0, reset.rxBps)
        assertEquals(1, reset.samples.size)
        assertFalse(reset.hasSpeedSample)
        assertEquals(DesktopLiveTraffic.EMPTY, history.reset())
    }

    @Test
    fun `live baseline and counter rollback preserve totals until a valid delta`() {
        val history = DesktopSpeedHistory()
        val first = history.recordLive(1_000, 100, 50)
        assertTrue(first.hasTrafficSample)
        assertFalse(first.hasSpeedSample)
        assertEquals(100L, first.rxBytes)
        val zero = history.recordLive(2_000, 100, 50)
        assertTrue(zero.hasSpeedSample)
        assertEquals(0.0, zero.rxBps)
        val rollback = history.recordLive(3_000, 10, 5)
        assertTrue(rollback.hasTrafficSample)
        assertFalse(rollback.hasSpeedSample)
        assertEquals(10L, rollback.rxBytes)
        assertTrue(rollback.samples.isEmpty())
        val recovered = history.recordLive(4_000, 30, 15)
        assertTrue(recovered.hasSpeedSample)
        assertEquals(20.0, recovered.rxBps)
        history.reset()
        assertFalse(history.recordLive(5_000, 500, 300).hasSpeedSample)
    }

    @Test
    fun `history is bounded`() {
        val history = DesktopSpeedHistory(maxSamples = 3)
        repeat(10) { history.record(1_000L * (it + 1), it * 10L, it * 10L) }
        assertEquals(3, history.record(11_000, 100, 100).samples.size)
        val noSamples = DesktopSpeedHistory(maxSamples = 0)
        noSamples.record(1_000, 0, 0)
        assertTrue(noSamples.record(1_250, 250, 500).samples.isEmpty())
        assertTrue(noSamples.record(1_500, 500, 1_000).samples.isEmpty())
        assertTrue(runCatching { DesktopSpeedHistory(maxSamples = -1) }.isFailure)
    }

    @Test
    fun `default history retains one averaged sample per second for an hour`() {
        val history = DesktopSpeedHistory()
        repeat(14_400) { index ->
            history.record(1_000L + index * 250L, index * 250L, index * 500L)
        }
        val samples = history.record(3_601_000, 3_600_000, 7_200_000).samples
        assertEquals(3_600, samples.size)
        assertEquals(1_000f to 2_000f, samples.first().rxBps to samples.first().txBps)
        assertEquals(1_000f to 2_000f, samples.last().rxBps to samples.last().txBps)
        val buckets = bucketizeTimeAligned(samples, 3_600_000, 60)
        assertTrue(buckets.all { it == (1_000f to 2_000f) })
    }

    @Test
    fun `subsecond speeds are averaged while current speed and totals stay immediate`() {
        val history = DesktopSpeedHistory()
        history.record(1_000, 0, 0)
        history.record(1_250, 250, 500)
        val current = history.record(1_500, 750, 1_000)
        assertEquals(2_000.0, current.rxBps)
        assertEquals(2_000.0, current.txBps)
        assertEquals(750L, current.rxBytes)
        assertEquals(1_000L, current.txBytes)
        assertEquals(1, current.samples.size)
        assertEquals(1_500f to 2_000f, current.samples.single().rxBps to current.samples.single().txBps)
        val beforeRollback = current.samples
        val afterRollback = history.record(1_750, 1, 1)
        assertEquals(0.0, afterRollback.rxBps)
        assertEquals(0.0, afterRollback.txBps)
        assertEquals(beforeRollback, afterRollback.samples)
        history.record(2_000, 500, 500)
        val afterExplicitReset = history.reset()
        assertEquals(DesktopLiveTraffic.EMPTY, afterExplicitReset)
        history.record(3_000, 0, 0)
        val firstAfterRestart = history.record(3_250, 250, 500)
        assertEquals(listOf(1_000f to 2_000f), firstAfterRestart.samples.map { it.rxBps to it.txBps })
    }

    @Test
    fun `same-second speed is weighted by elapsed time`() {
        val history = DesktopSpeedHistory()
        history.record(1_000, 0, 0)
        history.record(1_100, 100, 100)
        val current = history.record(1_500, 900, 500)
        assertEquals(1_800f to 1_000f, current.samples.single().rxBps to current.samples.single().txBps)
    }

    @Test
    fun `buckets are time aligned and empty history is zero filled`() {
        assertEquals(List(60) { 0f to 0f }, bucketizeTimeAligned(emptyList(), 60_000, 60))
        assertTrue(bucketizeTimeAligned(emptyList(), 60_000, 0).isEmpty())
        assertTrue(bucketizeTimeAligned(emptyList(), 10, 60).isEmpty())
        val buckets = bucketizeTimeAligned(listOf(DesktopSpeedSample(60_000, 5f, 7f)), 60_000, 60)
        assertEquals(5f to 7f, buckets.last())
    }

    @Test
    fun `invalid chart windows are empty and out-of-window data never leaks into current buckets`() {
        val samples = listOf(
            DesktopSpeedSample(20, 100f, 100f),
            DesktopSpeedSample(110, 8f, 4f),
            DesktopSpeedSample(115, 12f, 6f),
            DesktopSpeedSample(140, 20f, 10f),
        )
        assertEquals(emptyList<Pair<Float, Float>>(), bucketizeTimeAligned(samples, 40, 0))
        assertEquals(emptyList<Pair<Float, Float>>(), bucketizeTimeAligned(samples, 1, 2))
        assertEquals(listOf(10f to 5f, 20f to 10f), bucketizeTimeAligned(samples, 60, 2))
    }

    @Test
    fun `bandwidth scale labels descend to zero and omit invalid axes`() {
        assertTrue(chartAxisLabels(0f, 3).isEmpty())
        assertTrue(chartAxisLabels(5f, 0).isEmpty())
        assertEquals(listOf(11L, 7L, 4L, 0L), chartAxisLabels(11f, 3))
    }

    @Test
    fun `very long sessions retain hours and unavailable speeds show zero`() {
        assertEquals("00:00", formatSessionDuration(-1))
        assertEquals("25:01:01", formatSessionDuration(90_061_000))
        assertEquals("0 B/s", formatTrafficSpeed(-1.0))
        assertEquals("-1.0 KB", formatTrafficTotal(-1_024))
    }

    @Test
    fun `buckets use latest timestamp and average both directions across gaps`() {
        val samples = listOf(
            DesktopSpeedSample(10_000L, 4f, 8f),
            DesktopSpeedSample(6_999L, 99f, 99f),
            DesktopSpeedSample(8_000L, 2f, 4f),
            DesktopSpeedSample(7_000L, 1f, 2f),
            DesktopSpeedSample(8_500L, 4f, 8f),
        )
        assertEquals(
            listOf(1f to 2f, 3f to 6f, 0f to 0f, 4f to 8f),
            bucketizeTimeAligned(samples, windowMs = 4_000L, bucketCount = 4),
        )
    }

    @Test
    fun `formatters match Android labels`() {
        assertEquals("0 B/s", formatTrafficSpeed(0.0))
        assertEquals("512 B/s", formatTrafficSpeed(512.0))
        assertEquals("1.5 KB/s", formatTrafficSpeed(1_536.0))
        assertEquals("0 B", formatTrafficTotal(0))
        assertEquals("1.0 MB", formatTrafficTotal(1_048_576))
        assertEquals("00:00", formatSessionDuration(0))
        assertEquals("1:01:01", formatSessionDuration(3_661_000))
        assertEquals("-1m", chartTimeAgo(60))
        assertEquals("-1h", chartTimeAgo(3_600))
        assertEquals("-15s", chartTimeAgo(15))
        assertEquals(10_240f, chartNiceMax(0f))
        assertTrue(chartNiceMax(1_000f) >= 1_000f)
    }
}
