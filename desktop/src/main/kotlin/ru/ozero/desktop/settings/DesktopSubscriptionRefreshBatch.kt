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

private const val MAX_PARALLEL_SUBSCRIPTION_HOSTS = 3

/** Preserve catalogue order and cached data even if independently configured HTTPS hosts finish out of order. */
internal suspend fun refreshDesktopSubscriptionBatch(
    groups: List<DesktopSubscriptionGroup>,
    attemptedAt: Long,
    refresh: suspend (DesktopSubscriptionGroup, Long) -> DesktopSubscriptionGroup,
): List<DesktopSubscriptionGroup> = coroutineScope {
    val ordered = groups.sortedBy(DesktopSubscriptionGroup::userOrder)
    val lanes = ordered.withIndex().groupBy { (_, group) ->
        group.url.toHttpUrlOrNull()?.takeIf { it.isHttps && !group.allowInsecureTls }?.host?.removeSuffix(".")
    }
    if (null in lanes) {
        // Preserve the serial path for legacy sources: only verified HTTPS batches get parallelism.
        return@coroutineScope ordered.map {
            currentCoroutineContext().ensureActive()
            refreshOne(it, attemptedAt, refresh)
        }
    }
    // Same provider shares one lane across paths, ports, and alternate spellings of its host.
    val permits = Semaphore(MAX_PARALLEL_SUBSCRIPTION_HOSTS)
    lanes.values.map { lane ->
        async {
            lane.map { (index, group) ->
                currentCoroutineContext().ensureActive()
                index to permits.withPermit { refreshOne(group, attemptedAt, refresh) }
            }
        }
    }.awaitAll().flatten().sortedBy { it.first }.map { it.second }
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
        .sortedBy { index ->
            profileBytes(byId.getValue(original[index].id)) - profileBytes(original[index])
        }
    changes.forEach { index ->
        val old = original[index]
        val candidate = byId.getValue(old.id)
        result[index] = candidate
        if (!fits(result)) {
            result[index] = old.copy(
                lastAttemptAt = candidate.lastAttemptAt,
                lastRefreshErrorCode = DesktopSubscriptionClient.ERROR_BODY_TOO_LARGE,
            )
            // An existing catalogue can already occupy every byte. Keep it intact if even
            // the failure marker cannot be stored; the caller retains a session retry guard.
            if (!fits(result)) result[index] = old
        }
    }
    return result
}

private fun profileBytes(group: DesktopSubscriptionGroup): Long =
    group.profiles.sumOf { it.profileJson.toByteArray(Charsets.UTF_8).size.toLong() }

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
): List<DesktopSubscriptionGroup> = groups.sortedBy(DesktopSubscriptionGroup::userOrder).filter { group ->
    val updateInterval = group.autoUpdateDelayMinutes.toLong()
        .coerceIn(MIN_UPDATE_DELAY_MINUTES, MAX_UPDATE_DELAY_MINUTES) * MILLIS_PER_MINUTE
    !group.local &&
        group.autoUpdate &&
        hasElapsed(now, group.lastUpdated, updateInterval) &&
        hasElapsed(now, group.lastAttemptAt, FAILURE_RETRY_DELAY_MINUTES * MILLIS_PER_MINUTE)
}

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
