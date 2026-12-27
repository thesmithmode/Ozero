package ru.ozero.desktop.settings

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopSubscriptionBatchBoundaryTest {
    @Test
    fun `full store keeps its old entry when even failure metadata cannot fit`() {
        val original = listOf(subscription("large", 0), subscription("other", 1))
        val candidates = original.map { it.copy(lastUpdated = 500, lastAttemptAt = 500) }
        val result = fitDesktopSubscriptionRefreshes(original, candidates) { groups ->
            groups.first().lastAttemptAt == 0L && groups.first().lastRefreshErrorCode == null
        }

        assertEquals(original.first(), result.first())
        assertEquals(candidates.last(), result.last())
    }

    @Test
    fun `large earlier result cannot exhaust capacity needed by smaller independent updates`() {
        val original = (0 until 3).map { index -> subscription("source$index", index) }
        val candidates = original.mapIndexed { index, group ->
            group.copy(
                lastAttemptAt = 500,
                lastUpdated = 500,
                profiles = listOf(DesktopSubscriptionProfile("new$index", "New", "x".repeat(if (index == 0) 4 else 2))),
            )
        }
        val result = fitDesktopSubscriptionRefreshes(original, candidates) { groups ->
            groups.sumOf { group -> group.profiles.sumOf { it.profileJson.length } } <= 4
        }

        assertEquals(emptyList<DesktopSubscriptionProfile>(), result[0].profiles)
        assertEquals("body_too_large", result[0].lastRefreshErrorCode)
        assertEquals(candidates.drop(1), result.drop(1))
    }

    @Test
    fun `oversized refreshed source retains its cache and retry delay while other sources commit`() {
        val now = 2_000_000L
        val original = (0 until 9).map { index ->
            subscription("source$index", index).copy(
                profiles = listOf(DesktopSubscriptionProfile("old$index", "Cached", "{}")),
                serverCount = 1,
            )
        }
        val refreshed = original.mapIndexed { index, group ->
            group.copy(
                lastUpdated = now,
                lastAttemptAt = now,
                profiles = listOf(DesktopSubscriptionProfile("new$index", "New", "{}")),
            )
        }

        val result = fitDesktopSubscriptionRefreshes(original, refreshed) { groups ->
            groups.none { group -> group.profiles.any { it.id == "new2" } }
        }

        assertEquals(original[2].profiles, result[2].profiles)
        assertEquals(now, result[2].lastAttemptAt)
        assertEquals("body_too_large", result[2].lastRefreshErrorCode)
        assertEquals(
            refreshed.filterIndexed { index, _ -> index != 2 },
            result.filterIndexed { index, _ -> index != 2 },
        )
        assertEquals(emptyList<DesktopSubscriptionGroup>(), dueDesktopSubscriptions(result, now + 60_000L))
    }

    @Test
    fun `refresh records unknown failure without discarding cached subscription data`() = runBlocking {
        val cachedProfile = DesktopSubscriptionProfile("cached", "Cached profile", "{}")
        val group = subscription("cached", order = 0).copy(
            lastUpdated = 100L,
            profiles = listOf(cachedProfile),
            serverCount = 1,
        )

        val result = refreshDesktopSubscriptionBatch(listOf(group), attemptedAt = 500L) { _, _ ->
            throw IOException("offline fake failure")
        }

        assertEquals(1, result.size)
        assertEquals(500L, result.single().lastAttemptAt)
        assertEquals("unknown", result.single().lastRefreshErrorCode)
        assertEquals(100L, result.single().lastUpdated)
        assertEquals(listOf(cachedProfile), result.single().profiles)
        assertEquals(1, result.single().serverCount)
    }

    @Test
    fun `due check clamps update intervals to fifteen minutes and seven days`() {
        val now = 3_000_000_000L
        val minInterval = 15L * 60_000L
        val maxInterval = 7L * 24 * 60 * 60_000L
        val belowMinimum = subscription("below-minimum", order = 0).copy(
            autoUpdateDelayMinutes = 0,
            lastUpdated = now - minInterval + 1,
        )
        val atMinimum = subscription("at-minimum", order = 1).copy(
            autoUpdateDelayMinutes = -30,
            lastUpdated = now - minInterval,
        )
        val belowMaximum = subscription("below-maximum", order = 2).copy(
            autoUpdateDelayMinutes = Int.MAX_VALUE,
            lastUpdated = now - maxInterval + 1,
        )
        val atMaximum = subscription("at-maximum", order = 3).copy(
            autoUpdateDelayMinutes = Int.MAX_VALUE,
            lastUpdated = now - maxInterval,
        )

        assertEquals(
            listOf("at-minimum", "at-maximum"),
            dueDesktopSubscriptions(listOf(atMaximum, belowMaximum, atMinimum, belowMinimum), now)
                .map(DesktopSubscriptionGroup::id),
        )
    }

    @Test
    fun `editing an unchanged source preserves refresh data and a missing id is ignored`() {
        val profile = DesktopSubscriptionProfile("kept", "Kept profile", "{}")
        val existing = subscription("sub", order = 0, url = "https://source.example/list").copy(
            lastUpdated = 10L,
            lastAttemptAt = 20L,
            lastRefreshErrorCode = "timeout",
            bytesUsed = 30L,
            bytesRemaining = 40L,
            expiryDate = 50L,
            serverCount = 1,
            profiles = listOf(profile),
        )

        val updated = updateDesktopSubscriptionSource(
            groups = listOf(existing),
            id = "sub",
            name = "  Renamed  ",
            url = "  https://source.example/list  ",
        )

        assertEquals(existing.copy(name = "Renamed"), updated)
        assertNull(updateDesktopSubscriptionSource(listOf(existing), "missing", "Ignored", "https://new.example/list"))
    }

    private fun subscription(
        id: String,
        order: Int,
        url: String = "https://$id.example/sub",
    ) = DesktopSubscriptionGroup(id = id, name = id, url = url, userOrder = order)
}
