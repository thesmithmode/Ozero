package ru.ozero.commonvpn

import android.os.SystemClock
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId
import java.util.concurrent.atomic.AtomicLong

/** Process-local history; never persisted and shared across service instances. */
object AndroidEngineAttemptHistory {
    val instance = EngineAttemptHistory(SystemClock::elapsedRealtimeNanos)
    private val revision = AtomicLong()
    fun revision(): Long = revision.get()
    fun invalidate() {
        synchronized(instance) {
            revision.incrementAndGet()
            instance.clearAll()
        }
    }
}

internal fun EngineAttemptHistory.recordIfCurrent(
    expectedRevision: Long,
    currentRevision: () -> Long,
    network: Any,
    engine: EngineId,
    success: Boolean,
) {
    synchronized(this) {
        if (currentRevision() != expectedRevision) return
        if (success) succeeded(network, engine) else failed(network, engine)
    }
}
