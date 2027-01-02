package ru.ozero.app.ui

import ru.ozero.app.ui.components.bucketizeTrafficSamples

data class SpeedSample(
    val tsMs: Long,
    val rxBps: Float,
    val txBps: Float,
)

/** A corrected device clock starts a new live chart window. */
internal fun appendLiveSpeedSample(
    previous: List<SpeedSample>,
    sample: SpeedSample,
    maxPoints: Int,
): List<SpeedSample> {
    val window = if (previous.lastOrNull()?.let { it.tsMs > sample.tsMs } == true) emptyList() else previous
    return (window + sample).takeLast(maxPoints)
}

internal fun bucketizeTimeAligned(
    samples: List<SpeedSample>,
    windowMs: Long,
    bucketCount: Int,
): List<Pair<Float, Float>> = bucketizeTrafficSamples(
    samples,
    windowMs,
    bucketCount,
    SpeedSample::tsMs,
    SpeedSample::rxBps,
    SpeedSample::txBps,
)
