package ru.ozero.singboxsubscription

import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubscriptionRefreshScheduleTest {
    @Test
    fun `auto update predicate skips local manual groups without subscription url`() {
        val due = 24L * 60 * 60 * 1000
        val group = SubscriptionGroup(
            name = "Manual",
            subscriptionUrl = "",
            autoUpdate = true,
            lastUpdated = 0,
        )

        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now = due))
    }

    @Test
    fun `auto update predicate accepts due remote subscription`() {
        val due = 24L * 60 * 60 * 1000
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            lastUpdated = 0,
        )

        assertTrue(group.shouldRunSingboxSubscriptionUpdate(now = due))
    }

    @Test
    fun `auto update predicate uses individual delay`() {
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            autoUpdateDelay = 60,
            lastUpdated = 1L,
            lastAttemptAt = 1L,
        )

        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now = TimeUnit.MINUTES.toMillis(59)))
        // Timestamps are milliseconds and lastUpdated is 1, so at exactly 60 minutes
        // the interval has not quite elapsed.
        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now = TimeUnit.MINUTES.toMillis(60)))
        assertTrue(group.shouldRunSingboxSubscriptionUpdate(now = TimeUnit.MINUTES.toMillis(60) + 1))
    }

    @Test
    fun `auto update predicate treats future timestamps as elapsed after clock rollback`() {
        val now = TimeUnit.HOURS.toMillis(1)
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            lastUpdated = now + TimeUnit.DAYS.toMillis(1),
            lastAttemptAt = now + TimeUnit.DAYS.toMillis(1),
        )

        assertTrue(group.shouldRunSingboxSubscriptionUpdate(now))
    }

    @Test
    fun `auto update interval clamps unsafe values`() {
        val tooShort = SubscriptionGroup(name = "Short", autoUpdateDelay = Int.MIN_VALUE)
        val tooLong = SubscriptionGroup(name = "Long", autoUpdateDelay = Int.MAX_VALUE)

        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionRefreshSchedule.MIN_UPDATE_DELAY_MINUTES),
            tooShort.singboxSubscriptionUpdateIntervalMs(),
        )
        assertEquals(
            TimeUnit.MINUTES.toMillis(SubscriptionRefreshSchedule.MAX_UPDATE_DELAY_MINUTES),
            tooLong.singboxSubscriptionUpdateIntervalMs(),
        )
    }

    @Test
    fun `failed refresh is throttled until retry delay elapses`() {
        val now = TimeUnit.HOURS.toMillis(1)
        val group = SubscriptionGroup(
            name = "Remote",
            subscriptionUrl = "https://example.com/sub",
            lastAttemptAt = now - TimeUnit.MINUTES.toMillis(14),
        )

        assertFalse(group.shouldRunSingboxSubscriptionUpdate(now))
        assertTrue(
            group.shouldRunSingboxSubscriptionUpdate(
                now + TimeUnit.MINUTES.toMillis(1),
            ),
        )
    }
}
