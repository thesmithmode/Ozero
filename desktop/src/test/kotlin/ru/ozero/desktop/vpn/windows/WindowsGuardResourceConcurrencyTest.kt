package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardResourceConcurrencyTest {
    @Test
    fun replacementWaitsForConfirmedResourceCloseButUnrelatedLeaseCanFinish() {
        val closing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val attempts = AtomicInteger()
        val first = AutoCloseable {
            attempts.incrementAndGet()
            closing.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }
        val resources = ArrayDeque(listOf(first, AutoCloseable {}, AutoCloseable {}))
        val registry = WindowsScopedFlowLeaseRegistry<String, AutoCloseable>(
            resourceFactory = { resources.removeFirst() },
            installResource = { _, _ -> },
            pendingCleanupFailureMessage = "cleanup failed",
        )
        val previous = registry.acquire("one")
        val independent = registry.acquire("two")
        val worker = Executors.newSingleThreadExecutor()
        try {
            val close = worker.submit { previous.close() }
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            independent.close()
            assertThrows(IllegalStateException::class.java) { registry.requireNoLiveLeases() }
            assertThrows(IllegalStateException::class.java) { registry.acquire("one") }
            assertEquals(1, resources.size)
            resume.countDown()
            close.get(5, TimeUnit.SECONDS)
            registry.acquire("one").use {
                previous.close()
                assertThrows(IllegalStateException::class.java) { registry.requireNoLiveLeases() }
            }
            registry.requireNoLiveLeases()
            assertEquals(1, attempts.get())
        } finally {
            resume.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun concurrentTeardownRetriesFailedHandleCloseWithoutRepeatingSuccessfulRelease() {
        val entered = CountDownLatch(1)
        val retry = CountDownLatch(1)
        val closes = AtomicInteger()
        val releases = AtomicInteger()
        val removals = AtomicInteger()
        val active = AtomicBoolean()
        val failure = IOException("interrupted close")
        val lifecycle = WindowsGuardLifecycle(active) {
            WindowsEgressGuard.SemaphoreLease(
                releaseSemaphore = { releases.incrementAndGet() },
                closeHandle = {
                    if (closes.incrementAndGet() == 1) {
                        entered.countDown()
                        check(retry.await(5, TimeUnit.SECONDS))
                        throw failure
                    }
                    1
                },
            )
        }
        val lease = lifecycle.acquire { { removals.incrementAndGet() } }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val initial = workers.submit<Throwable?> { runCatching { lease.close() }.exceptionOrNull() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(active.get())
            assertThrows(WindowsEgressGuardException::class.java) { lifecycle.recover {} }
            val ready = CountDownLatch(1)
            val later = workers.submit {
                ready.countDown()
                lease.close()
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            retry.countDown()
            assertSame(failure, initial.get(5, TimeUnit.SECONDS))
            later.get(5, TimeUnit.SECONDS)
            lease.close()
            assertFalse(active.get())
            assertEquals(1, removals.get())
            assertEquals(1, releases.get())
            assertEquals(2, closes.get())
        } finally {
            retry.countDown()
            workers.shutdownNow()
        }
    }
}
