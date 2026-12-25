package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicBoolean

internal class DesktopHandoverRetryGate {
    private val retrying = AtomicBoolean(false)

    fun begin(isCurrentPrompt: Boolean): Boolean = isCurrentPrompt && retrying.compareAndSet(false, true)

    fun finish() {
        retrying.set(false)
    }
}
