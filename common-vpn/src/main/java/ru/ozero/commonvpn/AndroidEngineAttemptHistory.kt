package ru.ozero.commonvpn

import ru.ozero.enginescore.EngineAttemptHistory
import java.util.concurrent.atomic.AtomicLong

/** Process-local history; never persisted and shared across service instances. */
object AndroidEngineAttemptHistory {
    val instance = EngineAttemptHistory()
    private val revision = AtomicLong()
    fun revision(): Long = revision.get()
    fun invalidate() {
        revision.incrementAndGet()
        instance.clearAll()
    }
}
