package ru.ozero.desktop.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSubscriptionRefreshBatchTest {
    @Test
    fun `sorts profiles by normalized name while keeping source order disabled`() {
        val profiles = listOf(profile("z", name = "zeta"), profile("a", name = "ALPHA"), profile("b", name = "alpha"))

        assertEquals(profiles, sortDesktopSubscriptionProfiles(profiles, byName = false))
        assertEquals(listOf("a", "b", "z"), sortDesktopSubscriptionProfiles(profiles, byName = true).map { it.id })
    }

    @Test
    fun `sorts proven fastest first then unknown and failed without losing provider tie order`() {
        val profiles = listOf("unknown", "slow", "failed", "fast-a", "fast-b").map { profile(it) }
        val measured = mapOf(
            "slow" to ru.ozero.desktop.engines.singbox.DesktopServerProbeResult(latencyMs = 100),
            "fast-a" to ru.ozero.desktop.engines.singbox.DesktopServerProbeResult(latencyMs = 25),
            "fast-b" to ru.ozero.desktop.engines.singbox.DesktopServerProbeResult(latencyMs = 25),
            "failed" to ru.ozero.desktop.engines.singbox.DesktopServerProbeResult(unsupported = true),
        )
        assertEquals(
            listOf("fast-a", "fast-b", "slow", "unknown", "failed"),
            sortDesktopSubscriptionProfiles(profiles, false, measured).map { it.id },
        )
    }

    @Test
    fun `refreshes every group in display order and retains previous data for failed refreshes`() = runBlocking {
        val second = group("second", order = 1, name = "Second", url = "https://second.example/sub")
            .copy(profiles = listOf(profile("previous-profile")))
        val first = group("first", order = 0, name = "First", url = "https://first.example/sub")
        val attemptTimes = mutableListOf<Long>()
        val attemptIds = mutableListOf<String>()

        val result = refreshDesktopSubscriptionBatch(listOf(second, first), attemptedAt = 1234L) { group, now ->
            attemptIds += group.id
            attemptTimes += now
            if (group.id == "second") {
                throw DesktopSubscriptionRefreshException("timeout", "failed")
            }
            group.copy(lastUpdated = now, lastAttemptAt = now, profiles = listOf(profile("new-profile")))
        }

        assertEquals(listOf("first", "second"), attemptIds)
        assertEquals(listOf(1234L, 1234L), attemptTimes)
        assertEquals(1234L, result.first().lastUpdated)
        assertEquals("timeout", result.last().lastRefreshErrorCode)
        assertEquals(1234L, result.last().lastAttemptAt)
        assertEquals(listOf(profile("previous-profile")), result.last().profiles)
    }

    @Test
    fun `slow providers do not block requests to independent hosts or reorder results`() = runBlocking {
        withTimeout(5_000) {
            val sources = listOf(
                group("a1", 0, url = "https://SAME.example/one"),
                group("a2", 1, url = "https://same.example.:8443/two"),
                group("b", 2), group("c", 3), group("d", 4),
            )
            val entered = Channel<String>(Channel.UNLIMITED)
            val gates = sources.associate { it.id to CompletableDeferred<Unit>() }
            val result = async {
                refreshDesktopSubscriptionBatch(sources.reversed(), 123L) { item, now ->
                    entered.send(item.id)
                    gates.getValue(item.id).await()
                    item.copy(lastUpdated = now)
                }
            }
            val initial = List(3) { entered.receive() }.toSet()
            assertEquals(setOf("a1", "b", "c"), initial)
            yield()
            assertTrue(entered.tryReceive().isFailure)
            gates.getValue("c").complete(Unit)
            assertEquals("d", entered.receive())
            gates.getValue("a1").complete(Unit)
            assertEquals("a2", entered.receive())
            gates.values.forEach { it.complete(Unit) }
            assertEquals(sources.map { it.copy(lastUpdated = 123L) }, result.await())
        }
    }

    @Test
    fun `automatic refresh finishes empty sources first and keeps catalogue order`() = runBlocking {
        withTimeout(5_000) {
            val cached = group("cached", 0).copy(profiles = listOf(profile("keep")))
            val empty = group("empty", 1)
            val failed = group("failed", 2)
            val due = dueDesktopSubscriptions(listOf(failed, cached, empty), 2_000_000L)
            assertEquals(listOf(empty, failed, cached), due)
            val entered = Channel<String>(Channel.UNLIMITED)
            val gate = CompletableDeferred<Unit>()
            val result = async {
                refreshDesktopSubscriptionBatch(due, 2_000_000L, prioritizeEmpty = true) { item, _ ->
                    entered.send(item.id)
                    if (item == failed) throw DesktopSubscriptionRefreshException("timeout", "failed")
                    if (item == empty) gate.await()
                    item
                }
            }
            assertEquals(setOf("empty", "failed"), List(2) { entered.receive() }.toSet())
            yield()
            assertTrue(entered.tryReceive().isFailure)
            gate.complete(Unit)
            val updated = result.await()
            assertEquals("cached", entered.receive())
            assertEquals(listOf("cached", "empty", "failed"), updated.map { it.id })
            assertEquals("timeout", updated.last().lastRefreshErrorCode)
        }
    }

    @Test
    fun `legacy automatic refresh prioritizes empty groups while manual refresh follows display order`() = runBlocking {
        val cached = group("cached", 0).copy(profiles = listOf(profile("keep")))
        val empty = group("empty", 1, url = "http://legacy.example/sub")
        for (automatic in listOf(true, false)) {
            val entered = mutableListOf<String>()
            val updated = refreshDesktopSubscriptionBatch(
                listOf(cached, empty),
                7L,
                prioritizeEmpty = automatic,
            ) { item, _ ->
                entered += item.id
                item
            }
            assertEquals(if (automatic) listOf("empty", "cached") else listOf("cached", "empty"), entered)
            assertEquals(listOf(cached, empty), updated)
        }
    }

    @Test
    fun `legacy or invalid sources do not opt the batch into parallel requests`() = runBlocking {
        val legacySources = listOf(
            group("legacy", 1, url = "http://legacy.example/sub"),
            group("legacy", 1, url = "not a URL"),
            group("legacy", 1).copy(allowInsecureTls = true),
        )
        for (legacy in legacySources) {
            withTimeout(5_000) {
                val entered = Channel<String>(Channel.UNLIMITED)
                val next = CompletableDeferred<Unit>()
                val sources = listOf(group("first", 0), legacy, group("last", 2))
                val result = async {
                    refreshDesktopSubscriptionBatch(sources, 7L) { item, _ ->
                        entered.send(item.id)
                        if (item.id == "first") next.await()
                        item
                    }
                }
                assertEquals("first", entered.receive())
                yield()
                assertTrue(entered.tryReceive().isFailure)
                next.complete(Unit)
                assertEquals(sources, result.await())
                assertEquals(listOf("legacy", "last"), List(2) { entered.receive() })
            }
        }
    }

    @Test
    fun `cancelling a batch releases active providers without starting queued work`() = runBlocking {
        withTimeout(5_000) {
            val entered = Channel<String>(Channel.UNLIMITED)
            val stopped = mutableSetOf<String>()
            val request = async {
                refreshDesktopSubscriptionBatch((1..5).map { group("h$it", it) }, 1L) { item, _ ->
                    entered.send(item.id)
                    try {
                        awaitCancellation()
                    } finally {
                        stopped += item.id
                    }
                }
            }
            val active = List(3) { entered.receive() }.toSet()
            request.cancelAndJoin()
            assertEquals(active, stopped)
            assertTrue(entered.tryReceive().isFailure)
        }
    }

    @Test
    fun `propagates cancellation instead of reporting it as a refresh error`() {
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            runBlocking {
                refreshDesktopSubscriptionBatch(listOf(group("first", 0)), 1L) { _, _ ->
                    throw kotlinx.coroutines.CancellationException("cancelled")
                }
            }
        }
    }

    @Test
    fun `selects only due auto-update groups in display order`() {
        val now = 2_000_000L
        val dueFirst = group("first", order = 0).copy(autoUpdateDelayMinutes = 15)
        val manualOnly = group("manual", order = 1).copy(autoUpdate = false)
        val notDue = group("later", order = 2).copy(
            autoUpdateDelayMinutes = 15,
            lastAttemptAt = now - 15 * 60_000L + 1,
        )
        val dueLast = group("last", order = 3).copy(autoUpdateDelayMinutes = 15, lastUpdated = 0)

        val due = dueDesktopSubscriptions(listOf(dueLast, notDue, manualOnly, dueFirst), now)

        assertEquals(listOf("first", "last"), due.map(DesktopSubscriptionGroup::id))
    }

    @Test
    fun `retries failed long-interval updates after fifteen minutes`() {
        val now = 2_000_000_000L
        val interval = 12L * 60 * 60 * 1_000
        val failedAttempt = group("long-interval", order = 0).copy(
            autoUpdateDelayMinutes = 12 * 60,
            lastUpdated = now - interval,
            lastAttemptAt = now - 14 * 60_000L,
            lastRefreshErrorCode = "timeout",
        )

        assertEquals(emptyList<DesktopSubscriptionGroup>(), dueDesktopSubscriptions(listOf(failedAttempt), now))
        assertEquals(
            listOf("long-interval"),
            dueDesktopSubscriptions(listOf(failedAttempt.copy(lastAttemptAt = now - 15 * 60_000L)), now)
                .map(DesktopSubscriptionGroup::id),
        )
    }

    @Test
    fun `treats a clock rollback as elapsed like Android subscription refresh`() {
        val now = 2_000_000_000L
        val attemptedInFuture = group("clock-rollback", order = 0).copy(
            autoUpdateDelayMinutes = 12 * 60,
            lastUpdated = now + 1,
            lastAttemptAt = now + 1,
        )

        assertEquals(
            listOf("clock-rollback"),
            dueDesktopSubscriptions(listOf(attemptedInFuture), now).map(DesktopSubscriptionGroup::id),
        )
    }

    @Test
    fun `changing subscription source clears stale profiles and refresh metadata`() {
        val existing = group("sub", order = 0, url = "https://old.example/sub").copy(
            allowInsecureTls = true,
            lastUpdated = 10,
            lastAttemptAt = 20,
            lastRefreshErrorCode = "timeout",
            serverCount = 1,
            bytesUsed = 10,
            bytesRemaining = 20,
            expiryDate = 30,
            profiles = listOf(profile("old-profile")),
        )

        val updated = updateDesktopSubscriptionSource(
            groups = listOf(existing),
            id = "sub",
            name = "  Renamed  ",
            url = "  https://new.example/sub  ",
        )

        assertEquals("Renamed", updated?.name)
        assertEquals("https://new.example/sub", updated?.url)
        assertEquals(false, updated?.allowInsecureTls)
        assertEquals(0L, updated?.lastUpdated)
        assertEquals(0L, updated?.lastAttemptAt)
        assertEquals(emptyList<DesktopSubscriptionProfile>(), updated?.profiles)
        assertEquals(0, updated?.serverCount)
        assertEquals(0L, updated?.bytesUsed)
        assertEquals(0L, updated?.bytesRemaining)
        assertEquals(0L, updated?.expiryDate)
        assertEquals(null, updated?.lastRefreshErrorCode)
    }

    @Test
    fun `refresh failures without a typed code remain retryable as unknown`() = runBlocking {
        val source = group("source", order = 0).copy(
            lastUpdated = 100,
            profiles = listOf(profile("kept")),
            serverCount = 1,
        )

        val result = refreshDesktopSubscriptionBatch(listOf(source), attemptedAt = 200) { _, _ ->
            throw IllegalStateException("temporary failure")
        }.single()

        assertEquals(200, result.lastAttemptAt)
        assertEquals(100, result.lastUpdated)
        assertEquals("unknown", result.lastRefreshErrorCode)
        assertEquals(listOf(profile("kept")), result.profiles)
        assertEquals(1, result.serverCount)
    }

    @Test
    fun `subscription interval is clamped at both ends`() {
        val now = 2_000_000_000L
        val belowMinimum = group("minimum", order = 0).copy(
            autoUpdateDelayMinutes = 1,
            lastUpdated = now - 15 * 60_000L + 1,
        )
        val maximumDelay = 7L * 24 * 60 * 60_000
        val aboveMaximum = group("maximum", order = 1).copy(
            autoUpdateDelayMinutes = Int.MAX_VALUE,
            lastUpdated = now - maximumDelay + 1,
        )

        assertEquals(emptyList<DesktopSubscriptionGroup>(), dueDesktopSubscriptions(listOf(belowMinimum), now))
        assertEquals(
            listOf("minimum", "maximum"),
            dueDesktopSubscriptions(
                listOf(
                    belowMinimum.copy(lastUpdated = now - 15 * 60_000L),
                    aboveMaximum.copy(lastUpdated = now - maximumDelay),
                ),
                now,
            ).map(DesktopSubscriptionGroup::id),
        )
        assertEquals(emptyList<DesktopSubscriptionGroup>(), dueDesktopSubscriptions(listOf(aboveMaximum), now))
    }

    @Test
    fun `unchanged subscription source keeps refreshed data while a missing id is ignored`() {
        val existing = group("sub", order = 0, url = "https://same.example/sub").copy(
            allowInsecureTls = true,
            lastUpdated = 10,
            lastAttemptAt = 20,
            lastRefreshErrorCode = "timeout",
            profiles = listOf(profile("cached")),
            serverCount = 1,
            bytesUsed = 5,
            bytesRemaining = 7,
            expiryDate = 30,
        )

        val unchanged = updateDesktopSubscriptionSource(
            groups = listOf(existing),
            id = "sub",
            name = " Renamed ",
            url = " https://same.example/sub ",
        )

        assertEquals("Renamed", unchanged?.name)
        assertEquals("https://same.example/sub", unchanged?.url)
        assertEquals(existing.allowInsecureTls, unchanged?.allowInsecureTls)
        assertEquals(10, unchanged?.lastUpdated)
        assertEquals(20, unchanged?.lastAttemptAt)
        assertEquals("timeout", unchanged?.lastRefreshErrorCode)
        assertEquals(existing.profiles, unchanged?.profiles)
        assertEquals(1, unchanged?.serverCount)
        assertEquals(5, unchanged?.bytesUsed)
        assertEquals(7, unchanged?.bytesRemaining)
        assertEquals(30, unchanged?.expiryDate)
        assertEquals(null, updateDesktopSubscriptionSource(listOf(existing), "missing", "Name", "url"))
    }

    @Test
    fun `removing subscription compacts display order`() {
        val groups = listOf(group("first", 0), group("removed", 1), group("last", 2))

        val remaining = removeDesktopSubscriptionGroup(groups, "removed")

        assertEquals(listOf("first", "last"), remaining.map(DesktopSubscriptionGroup::id))
        assertEquals(listOf(0, 1), remaining.map(DesktopSubscriptionGroup::userOrder))
        val unchanged = removeDesktopSubscriptionGroup(groups, "missing")
        assertEquals(listOf("first", "removed", "last"), unchanged.map(DesktopSubscriptionGroup::id))
        assertEquals(
            emptyList<DesktopSubscriptionGroup>(),
            removeDesktopSubscriptionGroup(listOf(groups.first()), "first"),
        )
    }

    private fun group(
        id: String,
        order: Int,
        name: String = id,
        url: String = "https://$id.example/sub",
    ) = DesktopSubscriptionGroup(id = id, name = name, url = url, userOrder = order)

    private fun profile(id: String, name: String = id) =
        DesktopSubscriptionProfile(id = id, name = name, profileJson = "{}")
}
