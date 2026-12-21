package ru.ozero.app.ui

import ru.ozero.app.ui.components.bucketizeTrafficSamples

data class SpeedSample(
    val tsMs: Long,
    val rxBps: Float,
    val txBps: Float,
)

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
