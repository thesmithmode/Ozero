package ru.ozero.singboxsubscription

import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.util.concurrent.TimeUnit

object SubscriptionRefreshSchedule {
    const val MIN_UPDATE_DELAY_MINUTES = 15L
    internal const val MAX_UPDATE_DELAY_MINUTES = 7L * 24 * 60
    const val FAILURE_RETRY_DELAY_MINUTES = 15L
}

fun SubscriptionGroup.shouldRunSingboxSubscriptionUpdate(now: Long): Boolean =
    autoUpdate &&
        subscriptionUrl.isNotBlank() &&
        hasElapsed(now, lastUpdated, singboxSubscriptionUpdateIntervalMs()) &&
        hasElapsed(
            now,
            lastAttemptAt,
            TimeUnit.MINUTES.toMillis(SubscriptionRefreshSchedule.FAILURE_RETRY_DELAY_MINUTES),
        )

internal fun SubscriptionGroup.singboxSubscriptionUpdateIntervalMs(): Long =
    TimeUnit.MINUTES.toMillis(
        autoUpdateDelay.toLong().coerceIn(
            SubscriptionRefreshSchedule.MIN_UPDATE_DELAY_MINUTES,
            SubscriptionRefreshSchedule.MAX_UPDATE_DELAY_MINUTES,
        ),
    )

private fun hasElapsed(now: Long, timestamp: Long, delayMs: Long): Boolean =
    timestamp <= 0L || now < timestamp || now - timestamp >= delayMs
