package ru.ozero.desktop.vpn.windows

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardLeaseTeardownTest {
    private val active = AtomicBoolean()
    private val events = mutableListOf<String>()
    private var filterFailure: Throwable? = null
    private var releaseResult = 1

    private val lifecycle = WindowsGuardLifecycle(active) {
        WindowsEgressGuard.SemaphoreLease(
            releaseSemaphore = {
                events += "release"
                releaseResult
            },
            closeHandle = {
                events += "close"
                1
            },
        )
    }

    private fun acquire(): AutoCloseable {
        val lease = lifecycle.acquire {
            events += "install"
            val remove: () -> Unit = {
                events += "remove"
                filterFailure?.let {
                    filterFailure = null
                    throw it
                }
            }
            remove
        }
        // Exercise the guard's actual close wrapper without opening a native WFP engine.
        val type = WindowsEgressGuard::class.java.declaredClasses.single { it.simpleName == "GuardLease" }
        val constructor = type.getDeclaredConstructor(
            WindowsGuardLifecycle.Lease::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Map::class.java,
        )
        constructor.isAccessible = true
        return constructor.newInstance(lease, 7, 0, emptyMap<String, Int>()) as AutoCloseable
    }

    @Test
    fun `cancelled filter removal keeps exclusion and retries before releasing the semaphore`() {
        val guard = acquire()
        val cancelled = CancellationException("remove cancelled")
        filterFailure = cancelled
        val error = assertThrows(WindowsEgressGuardException::class.java) { guard.close() }
        assertSame(cancelled, error.cause)
        assertTrue(active.get())
        assertThrows(WindowsEgressGuardException::class.java) { acquire() }
        assertEquals(listOf("install", "remove"), events)
        guard.close()
        guard.close()
        assertFalse(active.get())
        assertEquals(listOf("install", "remove", "remove", "release", "close"), events)
    }

    @Test
    fun `reported release error after confirmed close cannot remove filters of a later lease`() {
        val first = acquire()
        releaseResult = 0
        val failure = assertThrows(WindowsEgressGuardException::class.java) { first.close() }
        assertTrue(failure.message.orEmpty().contains("ReleaseSemaphore"))
        releaseResult = 1
        assertFalse(active.get())
        val next = acquire()
        first.close()
        assertTrue(active.get())
        assertEquals(listOf("install", "remove", "release", "close", "install"), events)
        next.close()
        next.close()
        assertFalse(active.get())
        assertEquals(listOf("install", "remove", "release", "close", "install", "remove", "release", "close"), events)
    }
}
