package ru.ozero.desktop.vpn.core

/** Owns the scanner thread during blocking work, but never interrupts owned native cleanup. */
internal class DesktopProbeWorker(thread: Thread) {
    private enum class Phase { WORKING, NATIVE_START, CLEANUP, DETACHED }

    private val lock = Any()
    private var worker: Thread? = thread
    private var phase = Phase.WORKING
    private var cancellationRequested = false

    fun beginNativeStart(): Boolean = synchronized(lock) {
        if (cancellationRequested || phase != Phase.WORKING) return@synchronized false
        phase = Phase.NATIVE_START
        true
    }

    fun endNativeStart() = synchronized(lock) {
        check(phase == Phase.NATIVE_START)
        phase = Phase.WORKING
    }

    /** Returns true only when the first cancellation interrupted an in-progress native start. */
    fun requestCancellation(): Boolean = synchronized(lock) {
        if (cancellationRequested) return@synchronized false
        cancellationRequested = true
        if (phase == Phase.CLEANUP || phase == Phase.DETACHED) return@synchronized false
        worker?.interrupt()
        phase == Phase.NATIVE_START
    }

    fun <T> cleanup(action: () -> T): T {
        synchronized(lock) {
            check(phase == Phase.WORKING)
            phase = Phase.CLEANUP
        }
        val interrupted = Thread.interrupted()
        return try {
            action()
        } finally {
            synchronized(lock) { phase = Phase.WORKING }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun detach() = synchronized(lock) {
        worker = null
        phase = Phase.DETACHED
    }
}
