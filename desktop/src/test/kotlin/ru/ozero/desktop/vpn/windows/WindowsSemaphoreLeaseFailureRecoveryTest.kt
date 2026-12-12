package ru.ozero.desktop.vpn.windows

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsSemaphoreLeaseFailureRecoveryTest {
    @Test
    fun `close handle failure retries handle close without releasing semaphore twice`() {
        val releaseCalls = mutableListOf<Int>()
        val closeStatuses = ArrayDeque(listOf(0, 1))
        var closeCalls = 0
        val semaphore = WindowsEgressGuard.SemaphoreLease(
            releaseSemaphore = {
                releaseCalls += 1
                1
            },
            closeHandle = {
                closeCalls++
                closeStatuses.removeFirst()
            },
        )
        val active = AtomicBoolean()
        val lifecycle = WindowsGuardLifecycle(active) { semaphore }
        val lease = lifecycle.acquire { {} }

        val failure = assertThrows(WindowsEgressGuardException::class.java) { lease.close() }

        assertEquals("CloseHandle failed while releasing the WFP guard lease", failure.message)
        assertEquals(1, releaseCalls.size)
        assertEquals(1, closeCalls)
        assertFalse(semaphore.isClosed)
        assertTrue(active.get(), "the guard claim stays held while the native handle is open")

        lease.close()
        lease.close()

        assertEquals(1, releaseCalls.size, "a successful semaphore release is never repeated")
        assertEquals(2, closeCalls, "a failed handle close can be retried")
        assertTrue(semaphore.isClosed)
        assertFalse(active.get())
        semaphore.close()
        assertEquals(2, closeCalls, "a closed semaphore lease is idempotent")
    }

    @Test
    fun `failed semaphore release attempts handle close once and retry only closes handle`() {
        val releaseStatuses = ArrayDeque(listOf(0))
        val closeStatuses = ArrayDeque(listOf(0, 1))
        var releaseCalls = 0
        var closeCalls = 0
        val semaphore = WindowsEgressGuard.SemaphoreLease(
            releaseSemaphore = {
                releaseCalls++
                releaseStatuses.removeFirst()
            },
            closeHandle = {
                closeCalls++
                closeStatuses.removeFirst()
            },
        )

        val failure = assertThrows(WindowsEgressGuardException::class.java) { semaphore.close() }

        assertEquals("ReleaseSemaphore failed while releasing the WFP guard lease", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertEquals("CloseHandle failed while releasing the WFP guard lease", failure.suppressed.single().message)
        assertEquals(1, releaseCalls)
        assertEquals(1, closeCalls)
        assertFalse(semaphore.isClosed)

        semaphore.close()

        assertEquals(1, releaseCalls, "the failed ReleaseSemaphore call is not repeated")
        assertEquals(2, closeCalls, "the handle close can be retried after a failed release")
        assertTrue(semaphore.isClosed)
    }

    @Test
    fun `release failure still closes handle when cleanup succeeds`() {
        var releaseCalls = 0
        var closeCalls = 0
        val semaphore = WindowsEgressGuard.SemaphoreLease(
            releaseSemaphore = {
                releaseCalls++
                0
            },
            closeHandle = {
                closeCalls++
                1
            },
        )

        val failure = assertThrows(WindowsEgressGuardException::class.java) { semaphore.close() }

        assertEquals("ReleaseSemaphore failed while releasing the WFP guard lease", failure.message)
        assertTrue(semaphore.isClosed)
        assertEquals(1, releaseCalls)
        assertEquals(1, closeCalls)
        semaphore.close()
        assertEquals(1, releaseCalls)
        assertEquals(1, closeCalls)
    }
}
