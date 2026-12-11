package ru.ozero.app.warp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WarpNativeHandleRegistryTest {
    @Test
    fun registerIgnoresNegativeHandlesAndAcceptsZero() {
        val released = mutableListOf<Int>()
        val registry = WarpNativeHandleRegistry(released::add)

        registry.register(-1)
        registry.register(0)

        assertFalse(registry.isEmpty())
        registry.release(-1)
        registry.release(0)
        assertEquals(listOf(0), released)
        assertTrue(registry.isEmpty())
    }

    @Test
    fun repeatedRegistrationAndReleaseTurnOffOnlyOnce() {
        val released = mutableListOf<Int>()
        val registry = WarpNativeHandleRegistry(released::add)
        registry.register(17)
        registry.register(17)

        registry.release(17)
        registry.release(17)

        assertEquals(listOf(17), released)
        assertTrue(registry.isEmpty())
    }

    @Test
    fun releaseAllKeepsFailedHandleAndRetriesItOnNextCall() {
        val attempted = mutableListOf<Int>()
        var failHandle = 2
        val registry = WarpNativeHandleRegistry { handle ->
            attempted += handle
            if (handle == failHandle) error("native close failed")
        }
        registry.register(1)
        registry.register(2)

        assertFalse(registry.releaseAll())
        assertEquals(listOf(1, 2), attempted)
        assertFalse(registry.isEmpty())

        failHandle = -1
        assertTrue(registry.releaseAll())
        assertEquals(listOf(1, 2, 2), attempted)
        assertTrue(registry.isEmpty())
    }

    @Test
    fun concurrentReleaseClosesRegisteredHandleExactlyOnce() {
        val entered = CountDownLatch(1)
        val start = CountDownLatch(1)
        val calls = mutableListOf<Int>()
        val registry = WarpNativeHandleRegistry { handle ->
            synchronized(calls) { calls += handle }
            entered.countDown()
            check(start.await(2, TimeUnit.SECONDS))
        }
        registry.register(9)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit { registry.release(9) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val second = pool.submit { registry.release(9) }
            start.countDown()
            first.get(2, TimeUnit.SECONDS)
            second.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(9), calls)
            assertTrue(registry.isEmpty())
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }
}
