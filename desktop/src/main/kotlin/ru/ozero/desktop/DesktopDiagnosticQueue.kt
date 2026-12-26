package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Admission order and a bounded shutdown barrier for UI-owned diagnostic operations. */
internal class DesktopDiagnosticQueue {
    private val admission = Any()
    private val operations = Mutex()
    private var closing = false
    private val pending = mutableListOf<Job>()
    private var cancelled = false

    fun submit(scope: CoroutineScope, operation: suspend () -> Unit) {
        synchronized(admission) {
            if (closing) return
            pending.removeAll { job ->
                if (job.isCompleted && job.isCancelled) cancelled = true
                job.isCompleted
            }
            pending += scope.launch(start = CoroutineStart.UNDISPATCHED) {
                operations.withLock { withContext(Dispatchers.IO) { operation() } }
            }
        }
    }

    /** Wait for operations admitted so far without closing the queue. */
    suspend fun awaitPending() {
        val jobs = synchronized(admission) { pending.toList() }
        jobs.joinAll()
    }

    /** Call off the UI thread after engine shutdown, while its coroutine scope is still alive. */
    fun closeAndFlush(timeoutMillis: Long = 2_000): Boolean {
        val jobs = synchronized(admission) {
            closing = true
            pending.toList()
        }
        return runBlocking {
            withTimeoutOrNull(timeoutMillis) {
                jobs.joinAll()
                !cancelled && jobs.none { it.isCancelled }
            } ?: false
        }
    }
}
