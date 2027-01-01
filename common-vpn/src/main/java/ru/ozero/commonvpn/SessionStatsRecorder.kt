package ru.ozero.commonvpn

import android.os.SystemClock

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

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

data class SessionElapsedAnchor(val sessionId: Long, val elapsedStartMs: Long)

internal class SessionEndReceipt(val id: Long, private val record: suspend () -> Unit) {
    suspend operator fun invoke() = record()

    suspend fun writeWithRetry() {
        repeat(3) { attempt ->
            try {
                record()
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                PersistentLoggers.warn("SessionStatsRecorder", "endSession failed: ${e.javaClass.simpleName}")
                if (attempt < 2) delay(200L * (attempt + 1))
            }
        }
    }
}

class SessionEndWriteQueue internal constructor(private val scope: CoroutineScope) {
    private val pending = ConcurrentHashMap<Long, SessionEndReceipt>()

    internal fun launchStart(dispatcher: ContinuationInterceptor?, write: suspend () -> Unit): Job =
        scope.launch(dispatcher ?: EmptyCoroutineContext) { write() }

    internal fun submit(receipt: SessionEndReceipt) {
        if (pending.putIfAbsent(receipt.id, receipt) != null) return
        scope.launch { receipt.writeWithRetry() }
            .invokeOnCompletion { pending.remove(receipt.id, receipt) }
    }
}

internal object SessionEndWrites {
    val queue = SessionEndWriteQueue(CoroutineScope(SupervisorJob() + Dispatchers.IO))
}

/** Claim the session once and capture its counters before the tunnel controller resets. */
internal fun SessionStatsRecorder.claimSessionEnd(
    sessionId: AtomicReference<Long>,
    sessionStartMs: AtomicReference<Long>,
    controller: TunnelController,
    status: SessionStatsRecorder.Status,
    elapsedAnchorRef: AtomicReference<SessionElapsedAnchor?>? = null,
): SessionEndReceipt? {
    val id = sessionId.getAndSet(-1L)
    if (id < 0L) return null
    val startMs = sessionStartMs.getAndSet(0L)
    val endedAt = System.currentTimeMillis()
    val anchor = elapsedAnchorRef?.get()?.takeIf { it.sessionId == id }
    if (anchor != null) elapsedAnchorRef?.compareAndSet(anchor, null)
    return captureSessionEnd(startMs, anchor?.elapsedStartMs, endedAt, controller, status)(id)
}

/** Snapshot terminal data independently of whether the database has returned its start ID. */
internal fun SessionStatsRecorder.captureSessionEnd(
    startMs: Long,
    elapsedStartMs: Long?,
    endedAt: Long,
    controller: TunnelController,
    status: SessionStatsRecorder.Status,
): (Long) -> SessionEndReceipt {
    val durationMs = elapsedStartMs?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
        ?: if (startMs > 0L) (endedAt - startMs).coerceAtLeast(0L) else 0L
    val lastStats = controller.stats.value ?: controller.rawStats.value
    return { id ->
        SessionEndReceipt(id) {
            endSession(
                id = id,
                endedAt = endedAt,
                rxBytes = lastStats?.rxBytes ?: 0L,
                txBytes = lastStats?.txBytes ?: 0L,
                durationMs = durationMs,
                status = status,
            )
        }
    }
}
