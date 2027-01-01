package ru.ozero.desktop.settings

import ru.ozero.app.ui.components.bucketizeTrafficSamples
import ru.ozero.commonvpn.BytesFormatter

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
    val hasSpeedSample: Boolean = hasTrafficSample,
    val sessionElapsedStartMs: Long? = null,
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

    /** Keep the baseline unchanged between chart updates so the rate covers the whole interval. */
    internal fun recordLive(nowMs: Long, rxBytes: Long, txBytes: Long): DesktopLiveTraffic =
        recordLive(nowMs, rxBytes, txBytes, null)

    internal fun recordLive(
        nowMs: Long, rxBytes: Long, txBytes: Long, sessionElapsedStartMs: Long?,
    ): DesktopLiveTraffic {
        val rolledBack = nowMs < lastTs || rxBytes < lastRx || txBytes < lastTx
        if (hasPrevious && rolledBack) reset()
        if (hasPrevious && nowMs - lastTs < SPEED_SAMPLE_INTERVAL_MS) {
            if (current.sessionElapsedStartMs != sessionElapsedStartMs) {
                current = current.copy(sessionElapsedStartMs = sessionElapsedStartMs)
            }
            return current
        }
        return record(nowMs, rxBytes, txBytes, sessionElapsedStartMs)
    }

    fun record(nowMs: Long, rxBytes: Long, txBytes: Long): DesktopLiveTraffic =
        record(nowMs, rxBytes, txBytes, null)

    private fun record(nowMs: Long, rxBytes: Long, txBytes: Long, sessionElapsedStartMs: Long?): DesktopLiveTraffic {
        if (startMs == 0L) startMs = nowMs
        var rxBps = 0.0
        var txBps = 0.0
        val elapsed = nowMs - lastTs
        val countersMonotonic = rxBytes >= lastRx && txBytes >= lastTx
        val hasSpeedSample = hasPrevious && elapsed > 0L && countersMonotonic
        if (hasSpeedSample) {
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
            hasSpeedSample = hasSpeedSample,
            sessionElapsedStartMs = sessionElapsedStartMs,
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
        private const val SPEED_SAMPLE_INTERVAL_MS = 1_000L
    }
}

fun bucketizeTimeAligned(
    samples: List<DesktopSpeedSample>,
    windowMs: Long,
    bucketCount: Int,
): List<Pair<Float, Float>> = bucketizeTrafficSamples(
    samples,
    windowMs,
    bucketCount,
    DesktopSpeedSample::tsMs,
    DesktopSpeedSample::rxBps,
    DesktopSpeedSample::txBps,
)

fun formatTrafficTotal(bytes: Long): String = if (bytes == Long.MIN_VALUE) {
    "-${BytesFormatter.humanReadable(Long.MAX_VALUE)}"
} else {
    BytesFormatter.humanReadable(bytes)
}

fun formatTrafficSpeed(bytesPerSec: Double): String = BytesFormatter.humanReadablePerSec(bytesPerSec)

fun formatSessionDuration(ms: Long): String = BytesFormatter.durationHms(ms)
