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
        var semaphore: WindowsGuardSemaphore? = null
        var originalFailure: Throwable? = null
        try {
            semaphore = acquireSemaphore()
            recover()
        } catch (failure: Throwable) {
            originalFailure = failure
            throw failure
        } finally {
            try {
                semaphore?.close()
            } catch (releaseFailure: Throwable) {
                if (originalFailure != null) originalFailure.addSuppressed(releaseFailure) else throw releaseFailure
            } finally {
                active.set(false)
            }
        }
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
                closed = true
                semaphore.close()
            } finally {
                if (filtersRemoved && semaphore.isClosed) active.set(false)
            }
        }
    }
}
