package ru.ozero.app.ui.components

/** Groups chart samples into time-aligned buckets, including gaps in the history. */
internal fun <T> bucketizeTrafficSamples(
    samples: List<T>,
    windowMs: Long,
    bucketCount: Int,
    timestamp: (T) -> Long,
    rx: (T) -> Float,
    tx: (T) -> Float,
): List<Pair<Float, Float>> {
    if (bucketCount <= 0) return emptyList()
    val bucketMs = windowMs / bucketCount
    if (bucketMs <= 0L) return emptyList()
    val latestSampleMs = samples.maxOfOrNull(timestamp) ?: return List(bucketCount) { 0f to 0f }
    val firstBucketStart = (latestSampleMs / bucketMs) * bucketMs - (bucketCount - 1L) * bucketMs
    val sumsRx = FloatArray(bucketCount)
    val sumsTx = FloatArray(bucketCount)
    val counts = IntArray(bucketCount)
    for (sample in samples) {
        val index = Math.floorDiv(timestamp(sample) - firstBucketStart, bucketMs).toInt()
        if (index in 0 until bucketCount) {
            sumsRx[index] += rx(sample)
            sumsTx[index] += tx(sample)
            counts[index]++
        }
    }
    return List(bucketCount) { i ->
        if (counts[i] > 0) sumsRx[i] / counts[i] to sumsTx[i] / counts[i] else 0f to 0f
    }
}
