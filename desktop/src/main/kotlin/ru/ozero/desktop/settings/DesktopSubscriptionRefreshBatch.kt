package ru.ozero.desktop.settings

import kotlinx.coroutines.CancellationException

/** Refreshes every group in stable UI order while retaining each group's previous data on failure. */
internal suspend fun refreshDesktopSubscriptionBatch(
    groups: List<DesktopSubscriptionGroup>,
    attemptedAt: Long,
    refresh: suspend (DesktopSubscriptionGroup, Long) -> DesktopSubscriptionGroup,
): List<DesktopSubscriptionGroup> = groups.sortedBy(DesktopSubscriptionGroup::userOrder).map { group ->
    try {
        refresh(group, attemptedAt)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        group.copy(
            lastAttemptAt = attemptedAt,
            lastRefreshErrorCode = (failure as? DesktopSubscriptionRefreshException)?.errorCode ?: "unknown",
        )
    }
}

internal fun sortDesktopSubscriptionProfiles(
    profiles: List<DesktopSubscriptionProfile>,
    byName: Boolean,
): List<DesktopSubscriptionProfile> = if (byName) {
    profiles.sortedWith(compareBy<DesktopSubscriptionProfile> { it.name.lowercase() }.thenBy { it.id })
} else {
    profiles
}

internal fun dueDesktopSubscriptions(
    groups: List<DesktopSubscriptionGroup>,
    now: Long,
): List<DesktopSubscriptionGroup> = groups.sortedBy(DesktopSubscriptionGroup::userOrder).filter { group ->
    val updateInterval = group.autoUpdateDelayMinutes.toLong()
        .coerceIn(MIN_UPDATE_DELAY_MINUTES, MAX_UPDATE_DELAY_MINUTES) * MILLIS_PER_MINUTE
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
