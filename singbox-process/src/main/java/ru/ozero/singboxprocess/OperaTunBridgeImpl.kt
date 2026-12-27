package ru.ozero.singboxprocess

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.engineopera.OperaTunBridge
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.ISingboxProtector
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class OperaTunBridgeImpl(
    private val context: Context,
    private val startRpcTimeoutMs: Long = START_RPC_TIMEOUT_MS,
    private val abandonedCleanupTimeoutMs: Long = STOP_TIMEOUT_MS,
    private val readinessRpcTimeoutMs: Long = READINESS_RPC_TIMEOUT_MS,
    private val stopRpcTimeoutMs: Long = STOP_TIMEOUT_MS,
) : OperaTunBridge {
    private data class Session(
        val connection: ServiceConnection,
        val remote: ISingboxEngineProcess,
        val binder: IBinder,
        val owner: Long,
        val unbound: AtomicBoolean = AtomicBoolean(false),
        val readiness: AtomicReference<CompletableDeferred<Boolean>?> = AtomicReference(null),
    )

    private class PendingStart(val session: Session) {
        val ready = CompletableDeferred<Boolean>()
        val accepted = CompletableDeferred<Boolean>()
        val finished = CompletableDeferred<Unit>()
    }

    private class PendingStop(val session: Session) {
        val finished = CompletableDeferred<Unit>()
    }

    private val mutex = Mutex()

    @Volatile private var session: Session? = null
    private val pendingStart = AtomicReference<PendingStart?>(null)
    private val pendingStop = AtomicReference<PendingStop?>(null)
    private val cleanupUncertain = AtomicBoolean(false)
    internal var afterSessionClearedForStop: (() -> Unit)? = null

    override fun isStopConfirmed(): Boolean = session == null &&
        pendingStart.get() == null &&
        pendingStop.get() == null &&
        !cleanupUncertain.get()

    private val protector = object : ISingboxProtector.Stub() {
        override fun protect(socket: ParcelFileDescriptor): Boolean =
            socket.use { VpnSocketProtectorHolder.protect(it.fd) }
    }

    override suspend fun start(tunFd: Int, config: String): Boolean = mutex.withLock {
        clearDeadPending()
        if (pendingStart.get() != null || pendingStop.get() != null) return@withLock false
        stopLocked()
        clearDeadPending()
        if (pendingStop.get() != null) return@withLock false
        val remoteResult = CompletableDeferred<IBinder?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                remoteResult.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                remoteResult.complete(null)
            }

            override fun onBindingDied(name: ComponentName) {
                remoteResult.complete(null)
            }

            override fun onNullBinding(name: ComponentName) {
                remoteResult.complete(null)
            }
        }
        val owner = UUID.randomUUID().mostSignificantBits
        var bound = false
        var attempt: PendingStart? = null
        try {
            bound = context.bindService(
                Intent(context, OperaTunService::class.java),
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
            if (!bound) return@withLock false
            val binder = withTimeoutOrNull(BIND_TIMEOUT_MS) { remoteResult.await() } ?: return@withLock false
            if (!binder.isBinderAlive) return@withLock false
            val current = Session(connection, ISingboxEngineProcess.Stub.asInterface(binder), binder, owner)
            val startup = PendingStart(current)
            val duplicate = ParcelFileDescriptor.fromFd(tunFd)
            attempt = startup
            pendingStart.set(startup)
            launchNativeStart(startup, duplicate, config)
            val ready = withContext(Dispatchers.IO) {
                withTimeoutOrNull(startRpcTimeoutMs) { startup.ready.await() } == true
            }
            if (!ready) return@withLock false
            session = current
            startup.accepted.complete(true)
            pendingStart.compareAndSet(startup, null)
            true
        } finally {
            if (session == null && bound) {
                withContext(NonCancellable + Dispatchers.IO) {
                    val startup = attempt
                    if (startup == null) {
                        unbind(connection)
                    } else {
                        startup.accepted.complete(false)
                        val finished = withTimeoutOrNull(abandonedCleanupTimeoutMs) { startup.finished.await() }
                        if (finished == null) unbindOnce(startup.session)
                    }
                }
            }
        }
    }

    private fun clearDeadPending() {
        pendingStart.get()?.let { pending ->
            if (!pending.session.binder.isBinderAlive && pendingStart.compareAndSet(pending, null)) {
                pending.accepted.complete(false)
                unbindOnce(pending.session)
            }
        }
        pendingStop.get()?.let { pending ->
            if (!pending.session.binder.isBinderAlive && pendingStop.compareAndSet(pending, null)) {
                unbindOnce(pending.session)
            }
        }
    }

    private fun launchNativeStart(attempt: PendingStart, duplicate: ParcelFileDescriptor, config: String) {
        CoroutineScope(Dispatchers.IO).launch {
            val current = attempt.session
            try {
                val started = runCatching {
                    duplicate.use { current.remote.startWithConfig(current.owner, it, config, protector) }
                }.onFailure {
                    PersistentLoggers.warn("OperaTunBridge", "TUN start failed: ${it.javaClass.simpleName}")
                }.isSuccess
                val ready = started && !attempt.accepted.isCompleted && queryRuntime(current)
                attempt.ready.complete(ready)
                if (!attempt.accepted.await()) release(current)
            } finally {
                pendingStart.compareAndSet(attempt, null)
                attempt.finished.complete(Unit)
            }
        }
    }

    override suspend fun isRunning(): Boolean {
        val current = mutex.withLock { session } ?: return false
        val running = withContext(Dispatchers.IO) { queryRuntime(current) }
        return running && mutex.withLock { session === current }
    }

    private suspend fun queryRuntime(current: Session): Boolean {
        val pending = CompletableDeferred<Boolean>()
        val query = checkNotNull(current.readiness.updateAndGet { it ?: pending })
        if (query === pending) {
            CoroutineScope(Dispatchers.IO).launch {
                val running = runCatching { current.remote.runtimeRunning() }.getOrDefault(false)
                current.readiness.compareAndSet(pending, null)
                pending.complete(running)
            }
        }
        return withTimeoutOrNull(readinessRpcTimeoutMs) { query.await() } == true
    }

    override suspend fun stop() = mutex.withLock { stopLocked() }

    private suspend fun stopLocked() = withContext(NonCancellable + Dispatchers.IO) {
        val current = session
        if (current != null) {
            val pending = PendingStop(current)
            pendingStop.set(pending)
            session = null
            afterSessionClearedForStop?.invoke()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    release(current)
                } finally {
                    pendingStop.compareAndSet(pending, null)
                    pending.finished.complete(Unit)
                }
            }
            if (withTimeoutOrNull(stopRpcTimeoutMs) { pending.finished.await() } == null) {
                unbindOnce(current)
            }
        }
    }

    private fun release(current: Session) {
        try {
            if (!current.binder.isBinderAlive) return
            if (!current.remote.stopAndWait(current.owner, STOP_TIMEOUT_MS)) {
                cleanupUncertain.set(true)
                PersistentLoggers.warn("OperaTunBridge", "TUN stop was not acknowledged")
            }
        } catch (e: Exception) {
            cleanupUncertain.set(true)
            PersistentLoggers.warn("OperaTunBridge", "TUN process unavailable: ${e.javaClass.simpleName}")
        } finally {
            unbindOnce(current)
        }
    }

    private fun unbindOnce(current: Session) {
        if (current.unbound.compareAndSet(false, true)) unbind(current.connection)
    }

    private fun unbind(connection: ServiceConnection) {
        runCatching { context.unbindService(connection) }
            .onFailure { PersistentLoggers.warn("OperaTunBridge", "unbind failed: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 5_000L
        const val START_RPC_TIMEOUT_MS = 18_000L
        const val READINESS_RPC_TIMEOUT_MS = 2_000L
        const val STOP_TIMEOUT_MS = 3_000L
    }
}
