package ru.ozero.app.ui.stats

internal fun nextTrafficHistoryBoundary(
    startedAtValues: Sequence<Long>,
    now: Long,
    period: Long,
    segment: Long,
): Long {
    val nextSegment = now + segment - Math.floorMod(now, segment)
    val nextRow =
        startedAtValues
            .mapNotNull { startedAt ->
                when {
                    startedAt > now -> startedAt
                    startedAt >= now - period && startedAt < Long.MAX_VALUE - period -> startedAt + period + 1
                    else -> null
                }
            }.minOrNull()
    return if (nextRow == null) nextSegment else minOf(nextRow, nextSegment)
}
