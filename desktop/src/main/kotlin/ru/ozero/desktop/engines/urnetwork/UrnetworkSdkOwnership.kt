package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Serializes native SDK owners; active connections have priority over the relay. */
internal class UrnetworkSdkOwnership {
    private val lock = ReentrantLock()
    private val released = lock.newCondition()
    private var owner: Lease? = null
    private var activeWaiters = 0

    fun tryAcquireRelay(requestStop: () -> Unit): AutoCloseable? = lock.withLock {
        if (owner != null || activeWaiters != 0) return null
        Lease(requestStop).also { owner = it }
    }

    @Throws(InterruptedException::class)
    fun acquireActive(): AutoCloseable {
        lock.lockInterruptibly()
        try {
            activeWaiters++
            try {
                val stop = owner?.requestStop
                if (stop != null) {
                    lock.unlock()
                    try {
                        stop()
                    } finally {
                        lock.lock()
                    }
                }
                while (owner != null) released.await()
                return Lease(null).also { owner = it }
            } finally {
                activeWaiters--
                released.signalAll()
            }
        } finally {
            lock.unlock()
        }
    }

    private inner class Lease(val requestStop: (() -> Unit)?) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            lock.withLock {
                check(owner === this)
                owner = null
                released.signalAll()
            }
        }
    }
}

internal val urNetworkSdkOwnership = UrnetworkSdkOwnership()
