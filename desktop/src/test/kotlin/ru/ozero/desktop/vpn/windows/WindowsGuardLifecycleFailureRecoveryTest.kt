package ru.ozero.desktop.vpn.windows

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardLifecycleFailureRecoveryTest {
    @Test
    fun `semaphore acquisition failure during orphan recovery releases the process claim for retry`() {
        val active = AtomicBoolean()
        val acquisitionFailure = IllegalStateException("native semaphore acquisition failed")
        var acquisitions = 0
        var recoveryAttempts = 0
        val lifecycle = WindowsGuardLifecycle(active) {
            acquisitions++
            if (acquisitions == 1) throw acquisitionFailure
            FakeSemaphore()
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            lifecycle.recover { recoveryAttempts++ }
        }

        assertSame(acquisitionFailure, thrown)
        assertEquals(0, recoveryAttempts)
        assertFalse(active.get())

        lifecycle.recover { recoveryAttempts++ }

        assertEquals(2, acquisitions)
        assertEquals(1, recoveryAttempts)
        assertFalse(active.get())
    }

    @Test
    fun `semaphore acquisition failure releases the process claim without installing filters`() {
        val active = AtomicBoolean()
        val acquisitionFailure = IllegalStateException("native semaphore acquisition failed")
        var acquisitions = 0
        var installations = 0
        val lifecycle = WindowsGuardLifecycle(active) {
            acquisitions++
            if (acquisitions == 1) throw acquisitionFailure
            FakeSemaphore()
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            lifecycle.acquire {
                installations++
                {}
            }
        }

        assertSame(acquisitionFailure, thrown)
        assertFalse(active.get())
        assertEquals(0, installations)

        lifecycle.acquire {
            installations++;
            {}
        }.close()

        assertEquals(2, acquisitions)
        assertEquals(1, installations)
        assertFalse(active.get())
    }

    @Test
    fun `orphan recovery reports semaphore release failure after successful route recovery`() {
        val active = AtomicBoolean()
        val releaseFailure = IllegalStateException("native semaphore release failed")
        var acquisitions = 0
        val lifecycle = WindowsGuardLifecycle(active) {
            acquisitions++
            if (acquisitions == 1) FakeSemaphore(closeFailure = releaseFailure) else FakeSemaphore()
        }
        var recoveryAttempts = 0

        val thrown = assertThrows(IllegalStateException::class.java) {
            lifecycle.recover { recoveryAttempts++ }
        }

        assertSame(releaseFailure, thrown)
        assertEquals(1, recoveryAttempts)
        assertFalse(active.get())

        lifecycle.recover { recoveryAttempts++ }

        assertEquals(2, recoveryAttempts)
        assertFalse(active.get())
    }

    @Test
    fun `lease close releases process claim when semaphore reports closed with a failure`() {
        val active = AtomicBoolean()
        val events = mutableListOf<String>()
        val releaseFailure = IllegalStateException("semaphore handle close failed after release")
        val semaphore = FakeSemaphore(events, closeFailure = releaseFailure, closedBeforeFailure = true)
        val lifecycle = WindowsGuardLifecycle(active) { semaphore }
        val lease = lifecycle.acquire { { events += "filters-removed" } }

        val thrown = assertThrows(IllegalStateException::class.java) { lease.close() }

        assertSame(releaseFailure, thrown)
        assertEquals(listOf("filters-removed", "semaphore-close"), events)
        assertTrue(lease.isFiltersRemoved)
        assertTrue(semaphore.isClosed)
        assertFalse(active.get())
        lease.close()
        assertEquals(listOf("filters-removed", "semaphore-close"), events)
    }

    private class FakeSemaphore(
        private val events: MutableList<String> = mutableListOf(),
        private val closeFailure: Throwable? = null,
        private val closedBeforeFailure: Boolean = false,
    ) : WindowsGuardSemaphore {
        override var isClosed: Boolean = false
            private set

        override fun close() {
            events += "semaphore-close"
            if (closedBeforeFailure) isClosed = true
            closeFailure?.let { throw it }
            isClosed = true
        }
    }
}
