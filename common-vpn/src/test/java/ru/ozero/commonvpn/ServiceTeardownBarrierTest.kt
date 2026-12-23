package ru.ozero.commonvpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServiceTeardownBarrierTest {
    @Test
    fun `wait follows cleanup appended while previous cleanup is running`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val nextEntered = CompletableDeferred<Unit>()
        val nextRelease = CompletableDeferred<Unit>()
        ServiceTeardownBarrier.enqueue {
            entered.complete(Unit)
            release.await()
        }
        try {
            withTimeout(5_000) { entered.await() }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                ServiceTeardownBarrier.awaitIdle(10_000)
            }
            ServiceTeardownBarrier.enqueue {
                nextEntered.complete(Unit)
                nextRelease.await()
            }
            release.complete(Unit)
            withTimeout(5_000) { nextEntered.await() }
            assertFalse(waiter.isCompleted)
            nextRelease.complete(Unit)
            assertTrue(withTimeout(5_000) { waiter.await() })
        } finally {
            release.complete(Unit)
            nextRelease.complete(Unit)
        }
    }

    @Test
    fun `failed cleanup does not poison later waits`() = runBlocking {
        val completed = CompletableDeferred<Unit>()
        ServiceTeardownBarrier.enqueue { error("cleanup failed") }
        ServiceTeardownBarrier.enqueue { completed.complete(Unit) }
        assertTrue(ServiceTeardownBarrier.awaitIdle(5_000))
        assertTrue(completed.isCompleted)
    }

    @Test
    fun `cancelled wait does not cancel cleanup and later cleanup stays ordered`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<Int>()
        ServiceTeardownBarrier.enqueue {
            entered.complete(Unit)
            release.await()
            order.add(1)
        }
        try {
            withTimeout(5_000) { entered.await() }
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                ServiceTeardownBarrier.awaitIdle(10_000)
            }
            waiter.cancelAndJoin()
            ServiceTeardownBarrier.enqueue { order.add(2) }
            assertFalse(ServiceTeardownBarrier.awaitIdle(50))
        } finally {
            release.complete(Unit)
        }
        assertTrue(ServiceTeardownBarrier.awaitIdle(5_000))
        assertEquals(listOf(1, 2), order)
    }
}
