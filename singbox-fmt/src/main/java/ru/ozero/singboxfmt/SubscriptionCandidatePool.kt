package ru.ozero.singboxfmt

data class SubscriptionCandidatePool<T>(val candidates: List<T>, val truncated: Boolean)

fun <I, K, V> collectSubscriptionCandidates(
    inputs: Iterable<I>,
    limit: Int,
    cachedKeys: Set<K> = emptySet(),
    convert: (I) -> Pair<K, V>?,
): SubscriptionCandidatePool<V> {
    require(limit > 0)
    val remaining = cachedKeys.toMutableSet()
    val candidates = linkedMapOf<K, V>()
    var truncated = false
    for (input in inputs) {
        val (key, value) = convert(input) ?: continue
        val cached = remaining.remove(key)
        if (key in candidates) continue
        if (candidates.size < limit) {
            candidates[key] = value
        } else {
            truncated = true
            if (cached) candidates[key] = value
            if (remaining.isEmpty()) break
        }
    }
    return SubscriptionCandidatePool(candidates.values.toList(), truncated)
}
