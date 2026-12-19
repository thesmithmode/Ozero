package ru.ozero.desktop.settings

import java.util.Locale
import kotlin.math.abs

/** One speed measurement; mirrors the Android SpeedSample used by the home traffic chart. */
data class DesktopSpeedSample(val tsMs: Long, val rxBps: Float, val txBps: Float)

/** Immutable view of live tunnel traffic for the home chart. */
data class DesktopLiveTraffic(
    val samples: List<DesktopSpeedSample> = emptyList(),
    val rxBps: Double = 0.0,
    val txBps: Double = 0.0,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val sessionStartMs: Long = 0L,
    val hasTrafficSample: Boolean = false,
) {
    companion object {
        val EMPTY = DesktopLiveTraffic()
    }
}

/**
 * Turns monotonically growing byte counters into speed samples. A counter that goes backwards starts a
 * new measurement window instead of producing a negative speed.
 */
class DesktopSpeedHistory(private val maxSamples: Int = MAX_SAMPLES) {
    private val samples = ArrayDeque<DesktopSpeedSample>()
    private var lastTs = 0L
    private var lastRx = 0L
    private var lastTx = 0L
    private var startMs = 0L
    private var hasPrevious = false
    private var sampleSecond = Long.MIN_VALUE
    private var sampleElapsedTotal = 0L
    private var sampleRxBytes = 0L
    private var sampleTxBytes = 0L
    private var current = DesktopLiveTraffic.EMPTY

    init {
        require(maxSamples >= 0) { "maxSamples must not be negative" }
    }

    fun record(nowMs: Long, rxBytes: Long, txBytes: Long): DesktopLiveTraffic {
        if (startMs == 0L) startMs = nowMs
        var rxBps = 0.0
        var txBps = 0.0
        val elapsed = nowMs - lastTs
        if (hasPrevious && elapsed > 0L && rxBytes >= lastRx && txBytes >= lastTx) {
            rxBps = (rxBytes - lastRx) * 1000.0 / elapsed
            txBps = (txBytes - lastTx) * 1000.0 / elapsed
            recordSample(nowMs, elapsed, rxBytes - lastRx, txBytes - lastTx)
        }
        if (!hasPrevious || elapsed > 0L) {
            lastTs = nowMs
            lastRx = rxBytes
            lastTx = txBytes
            hasPrevious = true
        }
        current = DesktopLiveTraffic(
            samples = samples.toList(),
            rxBps = rxBps,
            txBps = txBps,
            rxBytes = rxBytes,
            txBytes = txBytes,
            sessionStartMs = startMs,
            hasTrafficSample = true,
        )
        return current
    }

    fun reset(): DesktopLiveTraffic {
        samples.clear()
        sampleSecond = Long.MIN_VALUE
        sampleElapsedTotal = 0L
        sampleRxBytes = 0L
        sampleTxBytes = 0L
        hasPrevious = false
        startMs = 0L
        current = DesktopLiveTraffic.EMPTY
        return current
    }

    private fun recordSample(nowMs: Long, elapsedMs: Long, rxDelta: Long, txDelta: Long) {
        if (maxSamples == 0) return
        val second = Math.floorDiv(nowMs, 1_000L)
        if (second != sampleSecond) {
            sampleSecond = second
            sampleElapsedTotal = 0L
            sampleRxBytes = 0L
            sampleTxBytes = 0L
        } else {
            samples.removeLast()
        }
        sampleElapsedTotal += elapsedMs
        sampleRxBytes += rxDelta
        sampleTxBytes += txDelta
        samples.addLast(
            DesktopSpeedSample(
                nowMs,
                (sampleRxBytes * 1_000.0 / sampleElapsedTotal).toFloat(),
                (sampleTxBytes * 1_000.0 / sampleElapsedTotal).toFloat(),
            ),
        )
        while (samples.size > maxSamples) samples.removeFirst()
    }

    companion object {
        const val MAX_SAMPLES = 3_600
    }
}

enum class DesktopChartTimeframe(val label: String, val seconds: Int, val buckets: Int) {
    M1("1м", 60, 60),
    M5("5м", 300, 30),
    M30("30м", 1_800, 30),
    H1("1ч", 3_600, 60),
}

fun bucketizeTimeAligned(
    samples: List<DesktopSpeedSample>,
    windowMs: Long,
    bucketCount: Int,
): List<Pair<Float, Float>> {
    if (bucketCount <= 0) return emptyList()
    val bucketMs = windowMs / bucketCount
    if (bucketMs <= 0L) return emptyList()
    val latestSampleMs = samples.maxOfOrNull { it.tsMs } ?: return List(bucketCount) { 0f to 0f }
    val firstBucketStart = (latestSampleMs / bucketMs) * bucketMs - (bucketCount - 1L) * bucketMs
    val sumsRx = FloatArray(bucketCount)
    val sumsTx = FloatArray(bucketCount)
    val counts = IntArray(bucketCount)
    for (sample in samples) {
        val index = Math.floorDiv(sample.tsMs - firstBucketStart, bucketMs).toInt()
        if (index in 0 until bucketCount) {
            sumsRx[index] += sample.rxBps
            sumsTx[index] += sample.txBps
            counts[index]++
        }
    }
    return List(bucketCount) { i ->
        if (counts[i] > 0) sumsRx[i] / counts[i] to sumsTx[i] / counts[i] else 0f to 0f
    }
}

private val CHART_NICE_LEVELS: FloatArray = floatArrayOf(
    1_000f,
    1_024f,
    1_000_000f,
    1_048_576f,
    1_000_000_000f,
    1_073_741_824f,
    1_000_000_000_000f,
    1_099_511_627_776f,
)
    .flatMap { unit ->
        listOf(1f, 2f, 2.5f, 5f, 10f, 20f, 25f, 30f, 50f, 100f, 200f, 250f, 500f, 1_000f).map { unit * it }
    }
    .toFloatArray()

fun chartNiceMax(bps: Float): Float {
    if (bps <= 0f) return 10_240f
    val maxAllowed = bps * 1.05f
    return CHART_NICE_LEVELS.firstOrNull { it >= bps && it <= maxAllowed } ?: maxAllowed
}

fun chartTimeAgo(seconds: Int): String = when {
    seconds >= 3_600 -> "-${seconds / 3_600}h"
    seconds >= 60 -> "-${seconds / 60}m"
    else -> "-${seconds}s"
}

private val BYTE_UNITS = arrayOf("B", "KB", "MB", "GB", "TB")

fun formatTrafficTotal(bytes: Long): String {
    if (bytes == 0L) return "0 B"
    val absBytes = abs(bytes.toDouble())
    if (absBytes < 1024.0) return "$bytes B"
    var value = absBytes
    var unit = 0
    while (value >= 1024.0 && unit < BYTE_UNITS.size - 1) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.US, "%.1f %s", if (bytes < 0) -value else value, BYTE_UNITS[unit])
}

fun formatTrafficSpeed(bytesPerSec: Double): String {
    if (bytesPerSec <= 0.0) return "0 B/s"
    if (bytesPerSec < 1024.0) return String.format(Locale.US, "%.0f B/s", bytesPerSec)
    var value = bytesPerSec
    var unit = 0
    while (value >= 1024.0 && unit < BYTE_UNITS.size - 1) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.US, "%.1f %s/s", value, BYTE_UNITS[unit])
}

fun formatSessionDuration(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}
