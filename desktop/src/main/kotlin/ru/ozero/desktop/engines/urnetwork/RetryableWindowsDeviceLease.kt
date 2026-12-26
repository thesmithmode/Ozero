package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.atomic.AtomicBoolean

/** Holds a URnetwork Wintun adapter until its interface settings have been restored. */
internal class RetryableWindowsDeviceLease(
    private val adapter: AutoCloseable,
    private val cleanup: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    @Synchronized
    override fun close() {
        if (closed.get()) return
        cleanup()
        adapter.close()
        closed.set(true)
    }
}
