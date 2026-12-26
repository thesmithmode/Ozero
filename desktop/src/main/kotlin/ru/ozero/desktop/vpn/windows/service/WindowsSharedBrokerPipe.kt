package ru.ozero.desktop.vpn.windows.service

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal interface WindowsAbortableBrokerPipe : WindowsBrokerPipe {
    fun abort()
}

/** Implementations must request cancellation without waiting for the RPC's own monitor. */
internal interface WindowsCancellableBrokerPipe : WindowsBrokerPipe {
    fun cancelPendingIo()
}

/** Serializes RPCs while allowing revocation to cancel an in-flight control operation. */
internal class WindowsSharedBrokerPipe(private val pipe: WindowsBrokerPipe) {
    private val state = java.lang.Object()
    private val rpcLock = ReentrantLock()
    private val closeLock = Any()
    private var references = 0
    private var revoked = false
    private var pipeClosed = false
    private var active: Handle? = null

    fun acquire(): WindowsAbortableBrokerPipe = synchronized(state) {
        check(!revoked && !pipeClosed) { "Windows shared broker connection is unavailable" }
        references++
        Handle()
    }

    private fun <T> call(handle: Handle, action: () -> T): T {
        check(rpcLock.tryLock(CANCEL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
            "Windows broker request queue is unavailable"
        }
        try {
            synchronized(state) {
                val handleOpen = !handle.retiring && !handle.released
                val pipeOpen = !revoked && !pipeClosed
                check(handleOpen && pipeOpen) {
                    "Windows shared broker connection is unavailable"
                }
                active = handle
            }
            try {
                return action()
            } finally {
                synchronized(state) {
                    active = null
                    state.notifyAll()
                }
            }
        } finally {
            rpcLock.unlock()
        }
    }

    private fun abortPipe() {
        synchronized(state) { revoked = true }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CANCEL_TIMEOUT_MILLIS)
        while (true) {
            cancelActive()
            if (awaitCancellation(deadline)) break
        }
        closePipe()
    }

    private fun cancelActive() = synchronized(closeLock) {
        val shouldCancel = synchronized(state) { active != null && !pipeClosed }
        if (shouldCancel) {
            val cancellable = pipe as? WindowsCancellableBrokerPipe
                ?: throw IllegalStateException("Windows broker RPC cannot be cancelled")
            cancellable.cancelPendingIo()
        }
    }

    private fun awaitCancellation(deadline: Long): Boolean = synchronized(state) {
        if (active == null) return@synchronized true
        val remaining = deadline - System.nanoTime()
        check(remaining > 0) { "Windows broker RPC cancellation is incomplete" }
        val waitMillis = minOf(CANCEL_RETRY_MILLIS, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
        state.wait(waitMillis)
        active == null
    }

    private fun release(handle: Handle) {
        val last = synchronized(state) {
            if (handle.released) return
            handle.retiring = true
            check(!handle.closing) { "Windows broker reference cleanup is already in progress" }
            check(active !== handle) { "Windows broker reference still has an active RPC" }
            check(references > 0) { "Windows broker reference count is invalid" }
            if (references == 1) {
                check(active == null) { "Windows broker connection still has an active RPC" }
                revoked = true
                handle.closing = true
                true
            } else {
                references--
                handle.released = true
                false
            }
        }
        if (last) {
            try {
                closePipe()
            } catch (failure: Throwable) {
                synchronized(state) { handle.closing = false }
                throw failure
            }
            synchronized(state) {
                references--
                handle.closing = false
                handle.released = true
            }
        }
    }

    private fun closePipe() = synchronized(closeLock) {
        if (synchronized(state) { pipeClosed }) return@synchronized
        pipe.close()
        synchronized(state) { pipeClosed = true }
    }

    private inner class Handle : WindowsAbortableBrokerPipe {
        var retiring = false
        var released = false
        var closing = false

        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response =
            call(this) { pipe.exchange(request) }

        override fun exchangeAllowRejection(
            request: WindowsNetworkBrokerProtocol.Request,
        ): WindowsNetworkBrokerProtocol.Response = call(this) { pipe.exchangeAllowRejection(request) }

        override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean =
            call(this) { pipe.stop(request) }

        override fun abort() {
            synchronized(state) { if (released) return }
            abortPipe()
        }
        override fun close() = release(this)
    }

    private companion object {
        const val CANCEL_TIMEOUT_MILLIS = 5_000L
        const val CANCEL_RETRY_MILLIS = 25L
    }
}
