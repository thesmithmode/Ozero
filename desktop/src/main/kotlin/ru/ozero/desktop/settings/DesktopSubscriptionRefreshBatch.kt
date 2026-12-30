package ru.ozero.desktop.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ru.ozero.singboxfmt.isSubscriptionExpired

private const val MAX_PARALLEL_SUBSCRIPTION_HOSTS = 3

/** Preserve catalogue order and cached data even if independently configured HTTPS hosts finish out of order. */
internal suspend fun refreshDesktopSubscriptionBatch(
    groups: List<DesktopSubscriptionGroup>,
    attemptedAt: Long,
    prioritizeEmpty: Boolean = false,
    refresh: suspend (DesktopSubscriptionGroup, Long) -> DesktopSubscriptionGroup,
): List<DesktopSubscriptionGroup> {
    val ordered = groups.sortedBy(DesktopSubscriptionGroup::userOrder)
    val hosts = ordered.map { group ->
        group.url.toHttpUrlOrNull()?.takeIf { it.isHttps && !group.allowInsecureTls }?.host?.removeSuffix(".")
    }
    val phases = if (prioritizeEmpty) {
        ordered.withIndex().partition { it.value.profiles.isEmpty() }.toList()
    } else {
        listOf(ordered.withIndex().toList())
    }
    return phases.flatMap { phase ->
        // A single legacy source keeps the entire batch serial, including the other phase.
        val lanes = if (null in hosts) listOf(phase) else phase.groupBy { hosts[it.index] }.values
        refreshPhase(lanes, attemptedAt, refresh)
    }.sortedBy { it.first }.map { it.second }
}

private suspend fun refreshPhase(
    lanes: Collection<List<IndexedValue<DesktopSubscriptionGroup>>>,
    attemptedAt: Long,
    refresh: suspend (DesktopSubscriptionGroup, Long) -> DesktopSubscriptionGroup,
): List<Pair<Int, DesktopSubscriptionGroup>> = coroutineScope {
    val permits = Semaphore(MAX_PARALLEL_SUBSCRIPTION_HOSTS)
    lanes.map { lane ->
        async {
            lane.map { (index, group) ->
                currentCoroutineContext().ensureActive()
                index to permits.withPermit { refreshOne(group, attemptedAt, refresh) }
            }
        }
    }.awaitAll().flatten()
}

private suspend fun refreshOne(
    group: DesktopSubscriptionGroup,
    attemptedAt: Long,
    refresh: suspend (DesktopSubscriptionGroup, Long) -> DesktopSubscriptionGroup,
): DesktopSubscriptionGroup = try {
    refresh(group, attemptedAt)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    group.copy(
        lastAttemptAt = attemptedAt,
        lastRefreshErrorCode = (failure as? DesktopSubscriptionRefreshException)?.errorCode ?: "unknown",
    )
}

/** Admit each result independently, preserving cached groups that would overflow the store. */
internal fun fitDesktopSubscriptionRefreshes(
    original: List<DesktopSubscriptionGroup>,
    candidates: List<DesktopSubscriptionGroup>,
    fits: (List<DesktopSubscriptionGroup>) -> Boolean,
): List<DesktopSubscriptionGroup> {
    if (fits(candidates)) return candidates
    val byId = candidates.associateBy(DesktopSubscriptionGroup::id)
    val result = original.toMutableList()
    val changes = original.indices.filter { index -> byId[original[index].id]?.let { it != original[index] } == true }
        .sortedWith(compareBy<Int> { index ->
            !isExpiredRefresh(original[index], byId.getValue(original[index].id))
        }.thenBy { index -> profileBytes(byId.getValue(original[index].id)) - profileBytes(original[index]) })
    changes.forEach { index ->
        val old = original[index]
        val candidate = byId.getValue(old.id)
        result[index] = candidate
        if (fits(result)) return@forEach
        if (isExpiredRefresh(old, candidate)) {
            fitExpiredRefresh(result, index, candidate, fits)
            return@forEach
        }
        result[index] = old.copy(
            lastAttemptAt = candidate.lastAttemptAt,
            lastRefreshErrorCode = SUBSCRIPTION_ERROR_BODY_TOO_LARGE,
        )
        // The caller retains a session retry guard if even the failure marker cannot fit.
        if (!fits(result)) result[index] = old
    }
    return result
}

private fun isExpiredRefresh(old: DesktopSubscriptionGroup, candidate: DesktopSubscriptionGroup): Boolean =
    old.profiles.isNotEmpty() && candidate.profiles.isEmpty() &&
        candidate.lastRefreshErrorCode == null && candidate.lastUpdated == candidate.lastAttemptAt &&
        isSubscriptionExpired(candidate.expiryDate, candidate.lastUpdated)

private fun fitExpiredRefresh(
    result: MutableList<DesktopSubscriptionGroup>,
    index: Int,
    candidate: DesktopSubscriptionGroup,
    fits: (List<DesktopSubscriptionGroup>) -> Boolean,
) {
    val names = candidate.unavailableChainNames.entries.toList()
    result[index] = candidate.copy(unavailableChainNames = emptyMap())
    check(fits(result))
    var low = 0
    var high = names.size
    while (low < high) {
        val count = (low + high + 1) / 2
        result[index] = candidate.copy(unavailableChainNames = names.take(count).associate { it.toPair() })
        if (fits(result)) low = count else high = count - 1
    }
    result[index] = candidate.copy(unavailableChainNames = names.take(low).associate { it.toPair() })
}

private fun profileBytes(group: DesktopSubscriptionGroup): Long =
    group.profiles.sumOf { (it.importedXhttpJson ?: it.profileJson).toByteArray(Charsets.UTF_8).size.toLong() }

/** Select in provider order, reserving the existing cap for the current manual choice and its chain. */
internal fun DesktopSubscriptionGroup.capSubscriptionProfiles(protectedIds: Set<String>): DesktopSubscriptionGroup {
    val limit = DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP
    if (profiles.size <= limit) return this
    val keep = profiles.asSequence().filter { it.id in protectedIds }.take(limit).map { it.id }.toMutableSet()
    for (profile in profiles) {
        if (keep.size >= limit) break
        keep.add(profile.id)
    }
    return copy(profiles = profiles.filter { it.id in keep })
}

/** Retain only labels for saved hops. A label never supplies a connection or a replacement ID. */
internal fun DesktopSubscriptionGroup.withPreviousChainNames(
    previous: DesktopSubscriptionGroup,
    chain: List<String>,
): DesktopSubscriptionGroup {
    val names = buildMap<String, String> {
        for (id in chain) {
            if (profiles.any { it.id == id }) continue
            val name = previous.profiles.firstOrNull { it.id == id }?.name ?: previous.unavailableChainNames[id]
            if (name != null) put(id, name)
        }
    }
    return if (names == unavailableChainNames) this else copy(unavailableChainNames = names)
}

internal fun sortDesktopSubscriptionProfiles(
    profiles: List<DesktopSubscriptionProfile>,
    byName: Boolean,
    probeResults: Map<String, ru.ozero.desktop.engines.singbox.DesktopServerProbeResult> = emptyMap(),
): List<DesktopSubscriptionProfile> = if (byName) {
    profiles.sortedWith(compareBy<DesktopSubscriptionProfile> { it.name.lowercase() }.thenBy { it.id })
} else {
    profiles.sortedWith(
        compareBy<DesktopSubscriptionProfile> { profile ->
            val result = probeResults[profile.id]
            when {
                result == null -> 1
                result.isSuccessful -> 0
                else -> 2
            }
        }.thenBy { probeResults[it.id]?.latencyMs ?: Long.MAX_VALUE }
    )
}

internal fun dueDesktopSubscriptions(
    groups: List<DesktopSubscriptionGroup>,
    now: Long,
    unpersistedAttempts: Map<String, Long> = emptyMap(),
): List<DesktopSubscriptionGroup> = groups.filter { group ->
    val updateInterval = group.autoUpdateDelayMinutes.toLong()
        .coerceIn(MIN_UPDATE_DELAY_MINUTES, MAX_UPDATE_DELAY_MINUTES) * MILLIS_PER_MINUTE
    val lastAttempt = unpersistedAttempts[group.id] ?: group.lastAttemptAt
    !group.local &&
        group.autoUpdate &&
        hasElapsed(now, group.lastUpdated, updateInterval) &&
        hasElapsed(now, lastAttempt, FAILURE_RETRY_DELAY_MINUTES * MILLIS_PER_MINUTE)
}.sortedWith(compareBy({ it.profiles.isNotEmpty() }, { it.userOrder }))

internal fun updateDesktopSubscriptionSource(
    groups: List<DesktopSubscriptionGroup>,
    id: String,
    name: String,
    url: String,
): DesktopSubscriptionGroup? {
    val existing = groups.firstOrNull { it.id == id } ?: return null
    val updatedUrl = url.trim()
    val sourceChanged = existing.url != updatedUrl
    return existing.copy(
        name = name.trim(),
        url = updatedUrl,
        builtinPresetKey = if (sourceChanged) null else existing.builtinPresetKey,
        // A trust exception belongs to the source the user approved, never its replacement.
        allowInsecureTls = !sourceChanged && existing.allowInsecureTls,
        lastUpdated = if (sourceChanged) 0 else existing.lastUpdated,
        lastAttemptAt = if (sourceChanged) 0 else existing.lastAttemptAt,
        lastRefreshErrorCode = if (sourceChanged) null else existing.lastRefreshErrorCode,
        bytesUsed = if (sourceChanged) 0 else existing.bytesUsed,
        bytesRemaining = if (sourceChanged) 0 else existing.bytesRemaining,
        expiryDate = if (sourceChanged) 0 else existing.expiryDate,
        profiles = if (sourceChanged) emptyList() else existing.profiles,
        serverCount = if (sourceChanged) 0 else existing.serverCount,
    )
}

internal fun removeDesktopSubscriptionGroup(
    groups: List<DesktopSubscriptionGroup>,
    id: String,
): List<DesktopSubscriptionGroup> = groups.asSequence()
    .filterNot { it.id == id }
    .sortedBy(DesktopSubscriptionGroup::userOrder)
    .mapIndexed { index, group -> group.copy(userOrder = index) }
    .toList()

private const val MILLIS_PER_MINUTE = 60_000L
private const val MIN_UPDATE_DELAY_MINUTES = 15L
private const val MAX_UPDATE_DELAY_MINUTES = 7L * 24 * 60
private const val FAILURE_RETRY_DELAY_MINUTES = 15L

private fun hasElapsed(now: Long, timestamp: Long, delayMillis: Long): Boolean =
    timestamp <= 0L || now < timestamp || now - timestamp >= delayMillis
