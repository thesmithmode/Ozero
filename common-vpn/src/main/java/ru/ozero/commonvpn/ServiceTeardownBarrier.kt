package ru.ozero.commonvpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.PersistentLoggers

// Process-wide because Android can create a new service while the old one is stopping.
// A caller can cancel its wait without cancelling the owner of the resources.
internal object ServiceTeardownBarrier {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var tail: CompletableDeferred<Unit>? = null

    fun launchTracked(cleanup: suspend () -> Unit): Job = synchronized(lock) {
        val job = scope.launch {
            runCatching { cleanup() }
                .onFailure { PersistentLoggers.warn(TAG, "tracked teardown failed: ${it.message}") }
        }
        enqueue { job.join() }
        job
    }

    fun track(job: Job) {
        enqueue { job.join() }
    }

    fun enqueue(cleanup: suspend () -> Unit) {
        synchronized(lock) {
            val previous = tail
            val completion = CompletableDeferred<Unit>()
            tail = completion
            scope.launch {
                try {
                    previous?.await()
                    cleanup()
                } catch (e: Throwable) {
                    PersistentLoggers.warn(TAG, "teardown failed: ${e.message}")
                } finally {
                    completion.complete(Unit)
                }
            }
        }
    }

    suspend fun awaitIdle(timeoutMs: Long): Boolean {
        return try {
            withTimeoutOrNull(timeoutMs) {
                while (true) {
                    val current = synchronized(lock) { tail } ?: return@withTimeoutOrNull true
                    current.await()
                    if (synchronized(lock) { tail === current }) return@withTimeoutOrNull true
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PersistentLoggers.warn(TAG, "previous teardown failed: ${e.message}")
            false
        }
    }

    private const val TAG = "ServiceTeardownBarrier"
}
