package ru.ozero.desktop.vpn.windows

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardLifecycleAcquireFailureMatrixTest {
    @Test
    fun `install failure releases semaphore and process claim before allowing a clean retry`() {
        val active = AtomicBoolean()
        val events = mutableListOf<String>()
        val semaphore = FakeSemaphore(events)
        val lifecycle = WindowsGuardLifecycle(active) {
            events += "semaphore.acquire"
            semaphore
        }
        val installFailure = IllegalStateException("WFP filter transaction failed")

        val thrown = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
            lifecycle.acquire {
                events += "filters.install"
                throw installFailure
            }
        }

        assertSame(installFailure, thrown)
        assertEquals(listOf("semaphore.acquire", "filters.install", "semaphore.close"), events)
        assertTrue(semaphore.isClosed)
        assertFalse(active.get())

        val lease = lifecycle.acquire {
            events += "retry.install"
            { events += "retry.filters.remove" }
        }
        assertTrue(active.get())
        lease.close()

        assertEquals(
            listOf(
                "semaphore.acquire", "filters.install", "semaphore.close",
                "semaphore.acquire", "retry.install", "retry.filters.remove", "semaphore.close",
            ),
            events,
        )
        assertFalse(active.get())
    }

    private class FakeSemaphore(
        private val events: MutableList<String>,
    ) : WindowsGuardSemaphore {
        override var isClosed: Boolean = false
            private set

        override fun close() {
            events += "semaphore.close"
            isClosed = true
        }
    }
}
