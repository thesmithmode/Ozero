package ru.ozero.desktop.vpn.windows

import java.util.concurrent.atomic.AtomicBoolean

internal interface WindowsGuardSemaphore : AutoCloseable {
    val isClosed: Boolean
}

internal class WindowsGuardLifecycle(
    private val active: AtomicBoolean,
    private val acquireSemaphore: () -> WindowsGuardSemaphore,
) {
    fun acquire(install: () -> (() -> Unit)): Lease {
        claim("A Windows full-tunnel WFP guard lease is already active in this process")
        var semaphore: WindowsGuardSemaphore? = null
        try {
            semaphore = acquireSemaphore()
            val removeFilters = install()
            return Lease(active, semaphore, removeFilters)
        } catch (failure: Throwable) {
            try {
                semaphore?.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            } finally {
                active.set(false)
            }
            throw failure
        }
    }

    fun recover(recover: () -> Unit) {
        claim("A live Windows WFP guard lease cannot be recovered")
        try {
            recoverClaimed(recover)
        } finally {
            active.set(false)
        }
    }

    private fun recoverClaimed(recover: () -> Unit) {
        val semaphore = acquireSemaphore()
        var originalFailure: Throwable? = null
        try {
            recover()
        } catch (failure: Throwable) {
            originalFailure = failure
        }
        try {
            semaphore.close()
        } catch (releaseFailure: Throwable) {
            val currentFailure = originalFailure
            if (currentFailure == null) {
                originalFailure = releaseFailure
            } else {
                currentFailure.addSuppressed(releaseFailure)
            }
        }
        originalFailure?.let { throw it }
    }

    private fun claim(message: String) {
        if (!active.compareAndSet(false, true)) throw WindowsEgressGuardException(message)
    }

    internal class Lease(
        private val active: AtomicBoolean,
        private val semaphore: WindowsGuardSemaphore,
        private val removeFilters: () -> Unit,
    ) : AutoCloseable {
        private var filtersRemoved = false
        private var closed = false
        val isFiltersRemoved: Boolean
            @Synchronized get() = filtersRemoved

        @Synchronized
        override fun close() {
            if (closed) return
            try {
                if (!filtersRemoved) {
                    removeFilters()
                    filtersRemoved = true
                }
                try {
                    semaphore.close()
                } finally {
                    // A failed native release must remain retryable unless the semaphore
                    // implementation confirms that the handle was actually closed.
                    closed = semaphore.isClosed
                }
            } finally {
                if (filtersRemoved && semaphore.isClosed) active.set(false)
            }
        }
    }
}
