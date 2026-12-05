package ru.ozero.desktop.vpn.windows

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsGuardLifecycleTest {
    @Test
    fun `acquire keeps process claim until persistent filters and native semaphore are removed`() {
        val state = AtomicBoolean()
        val events = mutableListOf<String>()
        val semaphore = FakeSemaphore(events)
        val lifecycle = WindowsGuardLifecycle(state) {
            events += "semaphore.acquire"
            semaphore
        }

        val lease = lifecycle.acquire {
            events += "filters.install"
            { events += "filters.remove" }
        }

        assertTrue(state.get())
        assertEquals(listOf("semaphore.acquire", "filters.install"), events)
        assertThrows(WindowsEgressGuardException::class.java) {
            lifecycle.acquire { error("duplicate acquisition must not reach installation") }
        }
        lease.close()
        lease.close()

        assertEquals(
            listOf("semaphore.acquire", "filters.install", "filters.remove", "semaphore.close"),
            events,
        )
        assertTrue(semaphore.isClosed)
        assertFalse(state.get())
    }

    @Test
    fun `install failure releases semaphore and process claim while preserving cleanup failure`() {
        val state = AtomicBoolean()
        val events = mutableListOf<String>()
        val releaseFailure = IllegalStateException("native release failed")
        val semaphore = FakeSemaphore(events, closeFailure = releaseFailure)
        val retrySemaphore = FakeSemaphore(events)
        var acquisitions = 0
        val lifecycle = WindowsGuardLifecycle(state) {
            if (acquisitions++ == 0) semaphore else retrySemaphore
        }
        val installFailure = IllegalArgumentException("WFP transaction failed")

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            lifecycle.acquire { throw installFailure }
        }

        assertSame(installFailure, thrown)
        assertEquals(listOf(releaseFailure), thrown.suppressed.toList())
        assertEquals(listOf("semaphore.close"), events)
        assertFalse(state.get())
        val retry = lifecycle.acquire {
            events += "retry.install"
            { events += "retry.remove" }
        }
        retry.close()
        assertTrue(retrySemaphore.isClosed)
    }

    @Test
    fun `orphan recovery releases ownership and keeps recovery error primary`() {
        val state = AtomicBoolean()
        val events = mutableListOf<String>()
        val releaseFailure = IllegalStateException("native release failed")
        val semaphore = FakeSemaphore(events, closeFailure = releaseFailure)
        val lifecycle = WindowsGuardLifecycle(state) { semaphore }
        val recoveryFailure = IllegalArgumentException("marker route recovery failed")

        val thrown = assertThrows(IllegalArgumentException::class.java) {
            lifecycle.recover {
                events += "recovery.run"
                throw recoveryFailure
            }
        }

        assertSame(recoveryFailure, thrown)
        assertEquals(listOf(releaseFailure), thrown.suppressed.toList())
        assertEquals(listOf("recovery.run", "semaphore.close"), events)
        assertFalse(state.get())
    }

    @Test
    fun `repeated successful orphan recovery is idempotent after the marker is removed`() {
        val state = AtomicBoolean()
        val events = mutableListOf<String>()
        val semaphores = mutableListOf<FakeSemaphore>()
        val lifecycle = WindowsGuardLifecycle(state) {
            events += "semaphore.acquire"
            FakeSemaphore(events).also(semaphores::add)
        }
        var markerPresent = true
        val recoverMarker = {
            events += "recovery.run"
            if (markerPresent) {
                events += "filters.remove"
                markerPresent = false
            }
        }

        lifecycle.recover(recoverMarker)
        lifecycle.recover(recoverMarker)

        assertEquals(
            listOf(
                "semaphore.acquire", "recovery.run", "filters.remove", "semaphore.close",
                "semaphore.acquire", "recovery.run", "semaphore.close",
            ),
            events,
        )
        assertTrue(semaphores.all { it.isClosed })
        assertFalse(state.get())
    }

    @Test
    fun `failed filter cleanup is fail closed and retryable without releasing the semaphore`() {
        val state = AtomicBoolean()
        val events = mutableListOf<String>()
        val semaphore = FakeSemaphore(events)
        val lifecycle = WindowsGuardLifecycle(state) { semaphore }
        var cleanupAttempts = 0
        val lease = lifecycle.acquire {
            {
                cleanupAttempts++
                events += "filters.remove.$cleanupAttempts"
                if (cleanupAttempts == 1) error("marker not available")
            }
        }

        assertThrows(IllegalStateException::class.java) { lease.close() }
        assertTrue(state.get(), "claim must remain held while persistent filters may still exist")
        assertFalse(semaphore.isClosed, "the process mutex must remain held while filters remain")
        assertEquals(listOf("filters.remove.1"), events)

        lease.close()

        assertEquals(listOf("filters.remove.1", "filters.remove.2", "semaphore.close"), events)
        assertFalse(state.get())
        assertTrue(semaphore.isClosed)
    }

    private class FakeSemaphore(
        private val events: MutableList<String>,
        private val closeFailure: Throwable? = null,
    ) : WindowsGuardSemaphore {
        override var isClosed: Boolean = false
            private set

        override fun close() {
            events += "semaphore.close"
            if (closeFailure != null) throw closeFailure
            isClosed = true
        }
    }
}
