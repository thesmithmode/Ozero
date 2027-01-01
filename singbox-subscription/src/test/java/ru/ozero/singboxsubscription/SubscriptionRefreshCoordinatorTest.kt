package ru.ozero.singboxsubscription

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup

class SubscriptionRefreshCoordinatorTest {
    private val group = SubscriptionGroup(id = 1, name = "group", subscriptionUrl = "https://example.com/one")

    @Test
    fun `inline incompatible waiter starts after owner finishes`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val release = CompletableDeferred<Unit>()
        var checks = 0
        val first = async(Dispatchers.Unconfined) {
            coordinator.refresh(group, true, false, { group }) { _, waited ->
                assertEquals(false, waited)
                release.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        val second = async(Dispatchers.Unconfined) {
            coordinator.refresh(group, false, false, {
                check(++checks <= 5) { "waiter repeatedly observed the completed flight" }
                group.copy(subscriptionUrl = "https://example.com/new")
            }) { _, waited ->
                assertTrue(waited)
                SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
            }
        }
        release.complete(Unit)
        assertEquals(1, first.await().getOrThrow())
        assertEquals(2, second.await().getOrThrow())
    }

    @Test
    fun `changed source or explicit insecure retry cannot share an earlier result`() = runBlocking {
        for (change in 0..3) {
            val coordinator = SubscriptionRefreshCoordinator()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var current = group
            var calls = 0
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.refresh(group, true, false, { current }) { _, _ ->
                    calls++
                    started.complete(Unit)
                    release.await()
                    SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
                }
            }
            started.await()
            val requested = if (change == 0) group.copy(subscriptionUrl = "https://example.com/two") else group
            if (change == 0 || change == 1) current = group.copy(subscriptionUrl = "https://example.com/two")
            if (change == 3) current = group.copy(updateWhenConnectedOnly = true)
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.refresh(requested, false, change == 2, { current }) { actual, waited ->
                    assertEquals(requested, actual)
                    assertTrue(waited)
                    calls++
                    SubscriptionRefreshCoordinator.Outcome(Result.success(2), requested)
                }
            }
            release.complete(Unit)
            withTimeout(5_000) {
                assertEquals(1, first.await().getOrThrow())
                assertEquals(2, second.await().getOrThrow())
            }
            assertEquals(2, calls)
        }
    }

    @Test
    fun `cancellation releases a live waiter to perform the refresh`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val entered = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, true, false, { group }) { _, _ ->
                entered.complete(Unit)
                blocked.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, false, false, { group }) { _, waited ->
                assertTrue(waited)
                SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
            }
        }
        first.cancelAndJoin()
        assertEquals(2, withTimeout(5_000) { second.await().getOrThrow() })
        val retry = coordinator.refresh(group, false, false, { group }) { _, _ ->
            SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
        }
        assertEquals(2, retry.getOrThrow())
    }

    @Test
    fun `cancelled waiter does not cancel owner or run its action`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, true, false, { group }) { _, _ ->
                release.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, false, false, { group }) { _, _ ->
                error("cancelled waiter ran its action")
            }
        }
        waiter.cancelAndJoin()
        release.complete(Unit)
        assertEquals(1, withTimeout(5_000) { first.await().getOrThrow() })
    }

    @Test
    fun `compatible waiter shares owner result`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, true, false, { group }) { _, _ ->
                release.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, false, false, { group }) { _, _ ->
                error("compatible waiter ran its action")
            }
        }
        release.complete(Unit)
        assertEquals(1, withTimeout(5_000) { first.await().getOrThrow() })
        assertEquals(1, withTimeout(5_000) { waiter.await().getOrThrow() })
    }

    @Test
    fun `late waiter cannot publish an older result after a new refresh`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val releaseOwner = CompletableDeferred<Unit>()
        val checkingCurrent = CompletableDeferred<Unit>()
        val releaseCurrent = CompletableDeferred<Unit>()
        var published = 0
        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, true, false, { group }) { _, _ ->
                releaseOwner.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, false, false, {
                checkingCurrent.complete(Unit)
                releaseCurrent.await()
                group
            }) { _, waited ->
                assertTrue(waited)
                SubscriptionRefreshCoordinator.Outcome(Result.success(3), group)
            }.onSuccess { published = it }
        }
        releaseOwner.complete(Unit)
        withTimeout(5_000) {
            assertEquals(1, owner.await().getOrThrow())
            checkingCurrent.await()
            val newer = coordinator.refresh(group, false, false, { group }) { _, _ ->
                SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
            }.onSuccess { published = it }
            assertEquals(2, newer.getOrThrow())
            assertEquals(2, published)
            releaseCurrent.complete(Unit)
            assertEquals(3, waiter.await().getOrThrow())
            assertEquals(3, published)
        }
    }

    @Test
    fun `different groups run independently and completed entries are removed`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val blocked = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, true, false, { group }) { _, _ ->
                blocked.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        for (id in 2L..101L) {
            val other = group.copy(id = id)
            val result = coordinator.refresh(other, false, false, { other }) { _, _ ->
                SubscriptionRefreshCoordinator.Outcome(Result.success(id.toInt()), other)
            }
            assertEquals(id.toInt(), result.getOrThrow())
        }
        val field = SubscriptionRefreshCoordinator::class.java.getDeclaredField("groups").apply { isAccessible = true }
        assertEquals<Set<*>>(setOf(group.id), (field.get(coordinator) as Map<*, *>).keys)
        blocked.complete(Unit)
        assertEquals(1, withTimeout(5_000) { first.await().getOrThrow() })
        assertTrue((field.get(coordinator) as Map<*, *>).isEmpty())
    }
}
