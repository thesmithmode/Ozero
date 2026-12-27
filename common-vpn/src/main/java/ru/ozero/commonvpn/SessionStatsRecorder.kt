package ru.ozero.commonvpn

import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicReference

interface SessionStatsRecorder {
    suspend fun startSession(engineId: String, startedAt: Long): Long
    suspend fun endSession(
        id: Long,
        endedAt: Long,
        rxBytes: Long,
        txBytes: Long,
        durationMs: Long,
        status: Status,
    )

    enum class Status { DISCONNECTED, FAILED }

    object NoOp : SessionStatsRecorder {
        override suspend fun startSession(engineId: String, startedAt: Long): Long = -1L
        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: Status,
        ) = Unit
    }
}

/** Claim the session once and capture its counters before the tunnel controller resets. */
internal fun SessionStatsRecorder.claimSessionEnd(
    sessionId: AtomicReference<Long>,
    sessionStartMs: AtomicReference<Long>,
    controller: TunnelController,
    status: SessionStatsRecorder.Status,
): (suspend () -> Unit)? {
    val id = sessionId.getAndSet(-1L)
    if (id < 0L) return null
    val startMs = sessionStartMs.getAndSet(0L)
    val endedAt = System.currentTimeMillis()
    val durationMs = if (startMs > 0L) (endedAt - startMs).coerceAtLeast(0L) else 0L
    val lastStats = controller.stats.value ?: controller.rawStats.value
    return {
        runCatching {
            endSession(
                id = id,
                endedAt = endedAt,
                rxBytes = lastStats?.rxBytes ?: 0L,
                txBytes = lastStats?.txBytes ?: 0L,
                durationMs = durationMs,
                status = status,
            )
        }.onFailure { PersistentLoggers.warn("SessionStatsRecorder", "endSession threw: ${it.message}") }
    }
}
