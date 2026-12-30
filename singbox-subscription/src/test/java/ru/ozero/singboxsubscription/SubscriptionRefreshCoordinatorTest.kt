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
            coordinator.refresh(group, true, false, { group }) {
                release.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        val second = async(Dispatchers.Unconfined) {
            coordinator.refresh(group, false, false, {
                check(++checks <= 5) { "waiter repeatedly observed the completed flight" }
                group.copy(subscriptionUrl = "https://example.com/new")
            }) {
                SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
            }
        }
        release.complete(Unit)
        assertEquals(1, first.await().getOrThrow())
        assertEquals(2, second.await().getOrThrow())
    }

    @Test
    fun `changed source or explicit insecure retry cannot share an earlier result`() = runBlocking {
        for (change in 0..2) {
            val coordinator = SubscriptionRefreshCoordinator()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var current = group
            var calls = 0
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.refresh(group, true, false, { current }) {
                    calls++
                    started.complete(Unit)
                    release.await()
                    SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
                }
            }
            started.await()
            val requested = if (change == 0) group.copy(subscriptionUrl = "https://example.com/two") else group
            if (change == 0 || change == 1) current = group.copy(subscriptionUrl = "https://example.com/two")
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.refresh(requested, false, change == 2, { current }) {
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
            coordinator.refresh(group, true, false, { group }) {
                entered.complete(Unit)
                blocked.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, false, false, { group }) {
                SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
            }
        }
        first.cancelAndJoin()
        assertEquals(2, withTimeout(5_000) { second.await().getOrThrow() })
        val retry = coordinator.refresh(group, false, false, { group }) {
            SubscriptionRefreshCoordinator.Outcome(Result.success(2), group)
        }
        assertEquals(2, retry.getOrThrow())
    }

    @Test
    fun `different groups run independently and completed entries are removed`() = runBlocking {
        val coordinator = SubscriptionRefreshCoordinator()
        val blocked = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            coordinator.refresh(group, true, false, { group }) {
                blocked.await()
                SubscriptionRefreshCoordinator.Outcome(Result.success(1), group)
            }
        }
        for (id in 2L..101L) {
            val other = group.copy(id = id)
            val result = coordinator.refresh(other, false, false, { other }) {
                SubscriptionRefreshCoordinator.Outcome(Result.success(id.toInt()), other)
            }
            assertEquals(id.toInt(), result.getOrThrow())
        }
        val field = SubscriptionRefreshCoordinator::class.java.getDeclaredField("flights").apply { isAccessible = true }
        assertEquals(1, (field.get(coordinator) as Map<*, *>).size)
        blocked.complete(Unit)
        assertEquals(1, withTimeout(5_000) { first.await().getOrThrow() })
        assertTrue((field.get(coordinator) as Map<*, *>).isEmpty())
    }
}
