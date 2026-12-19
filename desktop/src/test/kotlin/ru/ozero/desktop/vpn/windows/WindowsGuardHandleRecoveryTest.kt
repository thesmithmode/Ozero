package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
class WindowsGuardHandleRecoveryTest {
    private val active = AtomicBoolean()
    private val calls = mutableListOf<String>()
    private var release: () -> Int = { 1 }
    private var closeHandle: () -> Int = { 1 }
    private var removeFilters: () -> Unit = {}
    private val lifecycle = WindowsGuardLifecycle(active) {
        WindowsEgressGuard.SemaphoreLease(
            releaseSemaphore = {
                calls += "release"
                release()
            },
            closeHandle = {
                calls += "close"
                closeHandle()
            },
        )
    }

    private val owner = WindowsEgressGuard::class.java.getDeclaredField("activeGuardLease").apply {
        isAccessible = true
    }

    private fun acquire(index: Int): AutoCloseable {
        val lease = lifecycle.acquire {
            calls += "install"
            val remove: () -> Unit = {
                calls += "remove"
                removeFilters()
            }
            remove
        }
        val type = WindowsEgressGuard::class.java.declaredClasses.single { it.simpleName == "GuardLease" }
        val constructor = type.getDeclaredConstructor(
            WindowsGuardLifecycle.Lease::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Map::class.java,
        )
        constructor.isAccessible = true
        val guard = constructor.newInstance(lease, 7, index, emptyMap<String, Int>())
        check(guard is AutoCloseable)
        owner.set(null, guard)
        return guard
    }

    private fun withOwner(test: () -> Unit) {
        check(owner.get(null) == null)
        try {
            test()
        } finally {
            owner.set(null, null)
        }
    }

    @Test
    fun `an IPv6-only guard rejects IPv4 lookup and a mixed plan selects the first IPv4 adapter`() = withOwner {
        val guard = WindowsEgressGuard
        val ipv6 = WindowsEgressGuard.BypassEndpoint("2001:db8::1", 16, true)
        val ipv4 = WindowsEgressGuard.BypassEndpoint("192.0.2.1", 17, true)
        acquire(guard.ipv4UnderlayIndex(listOf(ipv6))).use {
            assertThrows(WindowsEgressGuardException::class.java) { guard.underlayInterfaceIndex() }
            assertThrows(IllegalArgumentException::class.java) {
                guard.permitUnderlayFlow(WindowsEgressGuard.UnderlayFlow(7, "", 0, "", 0))
            }
        }
        acquire(guard.ipv4UnderlayIndex(listOf(ipv6, ipv4, ipv4.copy(interfaceIndex = 18)))).use {
            assertEquals(17, guard.underlayInterfaceIndex())
        }
    }

    @Test
    fun `a pending handle cannot permit underlay or Telegram traffic through an earlier reference`() = withOwner {
        val guard = acquire(17)
        closeHandle = { 0 }
        assertThrows(WindowsEgressGuardException::class.java) { guard.close() }
        val invalidUnderlay = WindowsEgressGuard.UnderlayFlow(0, "", 0, "", 0)
        val invalidWarp = WindowsEgressGuard.WarpTelegramFlow("", 0, "", 0, "")
        val permits = listOf("permitUnderlayFlow" to invalidUnderlay, "permitWarpTelegramFlow" to invalidWarp)
        for ((method, flow) in permits) {
            val permit = guard.javaClass.getDeclaredMethod(method, flow.javaClass).apply { isAccessible = true }
            val failure = assertThrows(InvocationTargetException::class.java) { permit.invoke(guard, flow) }
            assertTrue(failure.cause is IllegalStateException)
            assertEquals("The Windows egress guard is closing", failure.cause?.message)
        }
        closeHandle = { 1 }
        guard.close()
        assertFalse(active.get())
    }

    @Test
    fun `queued permits cannot outlive close and concurrent retry closes only the failed handle`() = withOwner {
        val guard = acquire(18)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        closeHandle = {
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            closeHandle = { 1 }
            0
        }
        try {
            val first = pool.submit {
                assertThrows(WindowsEgressGuardException::class.java) { guard.close() }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val permit = pool.submit {
                val flow = WindowsEgressGuard.UnderlayFlow(0, "", 0, "", 0)
                assertThrows(IllegalStateException::class.java) {
                    WindowsEgressGuard.permitUnderlayFlow(flow)
                }
            }
            val retry = pool.submit { guard.close() }
            resume.countDown()
            listOf(first, permit, retry).forEach { it.get(5, TimeUnit.SECONDS) }
            assertFalse(active.get())
            assertEquals(listOf("install", "remove", "release", "close", "close"), calls)
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `publishing replacement before stale owner is cleared preserves the replacement`() = withOwner {
        val guard = acquire(21)
        val lock = WindowsEgressGuard::class.java.getDeclaredField("publicationLock").apply { isAccessible = true }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val close = synchronized(lock.get(null)) {
                val task = pool.submit { guard.close() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (active.get() && System.nanoTime() < deadline) Thread.yield()
                assertFalse(active.get())
                acquire(22)
                task
            }
            close.get(5, TimeUnit.SECONDS)
            assertEquals(22, WindowsEgressGuard.underlayInterfaceIndex())
            val replacement = owner.get(null)
            check(replacement is AutoCloseable)
            replacement.close()
            assertFalse(active.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `filter removal and handle close have independent retry points`() = withOwner {
        val guard = acquire(11)
        val filterError = WindowsEgressGuardException("filter failure")
        removeFilters = { throw filterError }
        assertSame(filterError, assertThrows(WindowsEgressGuardException::class.java) { guard.close() })
        assertEquals(11, WindowsEgressGuard.underlayInterfaceIndex())
        removeFilters = {}
        closeHandle = { 0 }
        val failure = assertThrows(WindowsEgressGuardException::class.java) { guard.close() }
        assertTrue(failure.message.orEmpty().contains("CloseHandle"))
        assertTrue(active.get())
        assertThrows(WindowsEgressGuardException::class.java) { WindowsEgressGuard.underlayInterfaceIndex() }
        assertThrows(WindowsEgressGuardException::class.java) { lifecycle.recover { error("still active") } }
        closeHandle = { 1 }
        guard.close()
        guard.close()
        assertEquals(listOf("install", "remove", "remove", "release", "close", "close"), calls)
        assertFalse(active.get())
        acquire(12).use { assertEquals(12, WindowsEgressGuard.underlayInterfaceIndex()) }
        assertFalse(active.get())
    }

    @Test
    fun `a delayed close of an already released guard preserves the new owner`() = withOwner {
        val previous = acquire(13)
        release = { 0 }
        assertThrows(WindowsEgressGuardException::class.java) { previous.close() }
        assertFalse(active.get())
        release = { 1 }
        acquire(14).use {
            previous.close()
            assertTrue(active.get())
            assertEquals(14, WindowsEgressGuard.underlayInterfaceIndex())
        }
        assertFalse(active.get())
    }

    @Test
    fun `throwing release does not increment twice and retries only closing the handle`() = withOwner {
        val guard = acquire(15)
        val failure = IOException("release interrupted")
        release = { throw failure }
        assertSame(failure, assertThrows(WindowsEgressGuardException::class.java) { guard.close() }.cause)
        assertTrue(active.get())
        guard.close()
        assertEquals(listOf("install", "remove", "release", "close"), calls)
        assertFalse(active.get())
    }

    @Test
    fun `release and handle errors retain the first error until repeated cleanup finishes`() = withOwner {
        val guard = acquire(16)
        release = { 0 }
        closeHandle = { 0 }
        val failure = assertThrows(WindowsEgressGuardException::class.java) { guard.close() }
        assertTrue(failure.message.orEmpty().contains("ReleaseSemaphore"))
        assertTrue(failure.suppressed.single().message.orEmpty().contains("CloseHandle"))
        assertThrows(WindowsEgressGuardException::class.java) { guard.close() }
        assertTrue(active.get())
        closeHandle = { 1 }
        guard.close()
        assertFalse(active.get())
        assertEquals(listOf("install", "remove", "release", "close", "close", "close"), calls)
    }
}
