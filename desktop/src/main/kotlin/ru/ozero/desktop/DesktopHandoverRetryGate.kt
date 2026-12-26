package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class DesktopHandoverRetryGate {
    private val retrying = AtomicBoolean(false)

    fun begin(isCurrentPrompt: Boolean): Boolean = isCurrentPrompt && retrying.compareAndSet(false, true)

    fun finish() {
        retrying.set(false)
    }
}

/** A dialog owns one cancellation callback, never the next attempt for the same engine. */
internal class DesktopHandoverRetryControl {
    private val cancelAction = AtomicReference<(() -> Boolean)?>(null)
    private val requested = AtomicBoolean(false)

    fun bind(action: () -> Boolean) {
        check(cancelAction.compareAndSet(null, action))
    }

    fun cancel(): Boolean {
        if (!requested.compareAndSet(false, true)) return false
        return runCatching { cancelAction.get()?.invoke() == true }.getOrDefault(false)
    }
}
