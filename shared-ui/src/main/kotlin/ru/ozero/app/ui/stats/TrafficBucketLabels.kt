package ru.ozero.app.ui.stats

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_BUCKET_LABELS = 5

internal fun formatTrafficBucketLabels(buckets: List<Long>, pattern: String): List<String> {
    if (buckets.isEmpty()) return emptyList()
    val ticks = if (buckets.size <= MAX_BUCKET_LABELS) {
        buckets
    } else {
        List(MAX_BUCKET_LABELS) { index ->
            buckets[(index.toLong() * buckets.lastIndex / (MAX_BUCKET_LABELS - 1)).toInt()]
        }
    }
    val format = SimpleDateFormat(pattern, Locale.getDefault())
    return ticks.map { format.format(Date(it)) }
}
