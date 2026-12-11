package ru.ozero.desktop.vpn.windows

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardLifecycleConflictMatrixTest {
    @Test
    fun `recovery is rejected while a live lease owns the process claim`() {
        val active = AtomicBoolean()
        val semaphore = FakeSemaphore()
        var semaphoreAcquisitions = 0
        var recoveries = 0
        val lifecycle = WindowsGuardLifecycle(active) {
            semaphoreAcquisitions++
            semaphore
        }
        val lease = lifecycle.acquire { {} }

        val failure = assertThrows(WindowsEgressGuardException::class.java) {
            lifecycle.recover { recoveries++ }
        }

        assertEquals("A live Windows WFP guard lease cannot be recovered", failure.message)
        assertEquals(1, semaphoreAcquisitions)
        assertEquals(0, recoveries)
        assertTrue(active.get())
        assertFalse(semaphore.isClosed)

        lease.close()
        assertFalse(active.get())
    }

    @Test
    fun `release failure keeps guard claim until semaphore closure is confirmed`() {
        val active = AtomicBoolean()
        val semaphore = FakeSemaphore(failCloseAttempts = 1)
        var acquisitions = 0
        val lifecycle = WindowsGuardLifecycle(active) {
            acquisitions++
            semaphore
        }
        val lease = lifecycle.acquire { {} }

        assertThrows(IllegalStateException::class.java) { lease.close() }

        assertTrue(active.get(), "the process claim remains held while the native semaphore may be live")
        assertFalse(semaphore.isClosed)
        assertThrows(WindowsEgressGuardException::class.java) { lifecycle.acquire { {} } }
        assertThrows(WindowsEgressGuardException::class.java) { lifecycle.recover {} }
        assertEquals(1, acquisitions, "conflicting operations must not acquire another semaphore")

        lease.close()

        assertTrue(semaphore.isClosed)
        assertFalse(active.get())
        assertEquals(2, semaphore.closeCalls)
        lifecycle.acquire { {} }.close()
        assertEquals(2, acquisitions)
    }

    @Test
    fun `recovery claim rejects nested install and recovery without allocating another semaphore`() {
        val active = AtomicBoolean()
        val semaphore = FakeSemaphore()
        var acquisitions = 0
        val lifecycle = WindowsGuardLifecycle(active) {
            acquisitions++
            semaphore
        }
        var recoveryCalls = 0

        lifecycle.recover {
            recoveryCalls++
            assertTrue(active.get())
            assertThrows(WindowsEgressGuardException::class.java) { lifecycle.acquire { {} } }
            assertThrows(WindowsEgressGuardException::class.java) { lifecycle.recover {} }
        }

        assertEquals(1, recoveryCalls)
        assertEquals(1, acquisitions)
        assertTrue(semaphore.isClosed)
        assertFalse(active.get())
    }

    private class FakeSemaphore(
        private var failCloseAttempts: Int = 0,
    ) : WindowsGuardSemaphore {
        var closeCalls = 0
            private set
        override var isClosed: Boolean = false
            private set

        override fun close() {
            closeCalls++
            if (failCloseAttempts > 0) {
                failCloseAttempts--
                throw IllegalStateException("native semaphore release failed")
            }
            isClosed = true
        }
    }
}
