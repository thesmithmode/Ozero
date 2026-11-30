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
