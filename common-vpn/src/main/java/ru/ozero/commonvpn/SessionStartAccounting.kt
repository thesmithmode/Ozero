package ru.ozero.commonvpn

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor

/** Owns only the pending start ID receipt, independently of the transport startup job. */
class SessionStartAccounting internal constructor(
    private val sessionIdRef: AtomicReference<Long>,
    private val sessionStartMsRef: AtomicReference<Long>,
    private val elapsedAnchorRef: AtomicReference<SessionElapsedAnchor?>,
    private val writes: SessionEndWriteQueue = SessionEndWrites.queue,
) {
    private class PendingStart(val wallStartMs: Long, val elapsedStartMs: Long) {
        var id: Long? = null
        var terminal: ((Long) -> SessionEndReceipt)? = null
    }

    private val lock = Any()
    private var pending: PendingStart? = null

    internal suspend fun recordStart(
        recorder: SessionStatsRecorder,
        engine: String,
        wallStartMs: Long,
        elapsedStartMs: Long,
        isCurrent: () -> Boolean,
    ) {
        val context = currentCoroutineContext()
        val owner = PendingStart(wallStartMs, elapsedStartMs)
        synchronized(lock) {
            context.ensureActive()
            if (!isCurrent() || pending != null || sessionIdRef.get() >= 0L) return
            pending = owner
            sessionStartMsRef.set(wallStartMs)
        }
        // The accepted session's storage operation survives cancellation of its startup wait.
        writes.launchStart(context[ContinuationInterceptor]) {
            val id = runCatching { recorder.startSession(engine, wallStartMs) }.getOrDefault(-1L)
            val receipt = synchronized(lock) {
                owner.id = id
                owner.terminal?.let { if (id >= 0L) it(id) else null }
            }
            receipt?.let(writes::submit)
        }.join()
        synchronized(lock) {
            context.ensureActive()
            // Only the awaiting startup publishes its own pending receipt after a normal join.
            if (pending === owner) {
                val id = owner.id ?: -1L
                elapsedAnchorRef.set(if (id >= 0L) SessionElapsedAnchor(id, owner.elapsedStartMs) else null)
                sessionIdRef.set(id)
                pending = null
            }
        }
    }

    internal fun endPending(
        recorder: SessionStatsRecorder,
        controller: TunnelController,
        status: SessionStatsRecorder.Status,
    ): Boolean {
        val receipt = synchronized(lock) {
            val owner = pending ?: return false
            val terminal = recorder.captureSessionEnd(
                owner.wallStartMs, owner.elapsedStartMs, System.currentTimeMillis(), controller, status,
            )
            owner.terminal = terminal
            pending = null
            sessionStartMsRef.set(0L)
            owner.id?.takeIf { it >= 0L }?.let(terminal)
        }
        receipt?.let(writes::submit)
        return true
    }
}
