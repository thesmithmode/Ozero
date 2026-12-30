package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import kotlinx.coroutines.CoroutineScope
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.StartResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class SingboxServiceBinding(
    private val context: Context,
    private val scope: CoroutineScope,
    private val state: SingboxRuntimeState,
    private val releaseSession: () -> Unit,
    private val processDied: () -> Unit,
) : SingboxServiceConnection.Host {
    override val bindLock = state.bindLock
    override var proxy by state::proxy
    override var serviceConn by state::serviceConn
    override var engineBinder by state::engineBinder
    override var deathRecipient by state::deathRecipient
    override var engineProcessId by state::engineProcessId

    fun bindOrFail(): StartResult.Failure? {
        val conn: ServiceConnection
        val connectionId: Long
        val latch = CountDownLatch(1)
        synchronized(bindLock) {
            if (proxy != null) return null
            connectionId = state.connectionGeneration.incrementAndGet()
            serviceConn?.let { unbindService(it, "replaceBinding") }
            unlinkDeath()
            conn = SingboxServiceConnection(connectionId, latch, this)
            serviceConn = conn
            val component = ComponentName(context, "ru.ozero.singboxprocess.SingboxEngineService")
            val intent = Intent().apply { this.component = component }
            val bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            if (!bound) {
                unbindService(conn, "bindRejected", connectionId)
                if (isCurrentConnection(connectionId, conn)) serviceConn = null
                return StartResult.Failure("bindService failed for SingboxEngineService — registered in manifest?")
            }
        }
        val connected = latch.await(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        synchronized(bindLock) {
            if (!connected) {
                if (isCurrentConnection(connectionId, conn)) {
                    unlinkDeath()
                    proxy = null
                    engineProcessId = -1
                    unbindService(conn, "bindTimeout", connectionId)
                    state.connectionGeneration.incrementAndGet()
                    serviceConn = null
                }
                return StartResult.Failure("SingboxEngineService bind timeout after ${CONNECT_TIMEOUT_S}s")
            }
            return if (proxy == null) {
                if (isCurrentConnection(connectionId, conn)) {
                    serviceConn = null
                    unbindService(conn, "proxyNull", connectionId)
                }
                StartResult.Failure("SingboxEngineService proxy null after bind")
            } else {
                null
            }
        }
    }

    fun close() {
        synchronized(bindLock) {
            state.connectionGeneration.incrementAndGet()
            unlinkDeath()
            proxy = null
            serviceConn?.let { unbindService(it, "close") }
            serviceConn = null
        }
    }

    override fun isCurrentConnection(generation: Long, connection: ServiceConnection): Boolean =
        state.connectionGeneration.get() == generation && serviceConn === connection

    override fun invalidateLifecycle() {
        state.lifecycleGeneration.incrementAndGet()
    }
    override fun clearRuntimeState() = state.clearRuntimeState()
    override fun releaseDisconnectedSession() = releaseSession()
    override fun logProcessExit(processId: Int) = logSingboxProcessExitInfo(context, scope, processId)
    override fun onProcessDied() = processDied()

    override fun unlinkDeath() {
        val b = engineBinder
        val r = deathRecipient
        if (b != null && r != null) {
            runCatching { b.unlinkToDeath(r, 0) }.onFailure {
                logIpcFailure("unlinkToDeath", it, state.connectionGeneration.get(), engineProcessId)
            }
        }
        engineBinder = null
        deathRecipient = null
    }

    fun logIpcFailure(operation: String, failure: Throwable) =
        logIpcFailure(operation, failure, state.lifecycleGeneration.get(), engineProcessId)

    fun logIpcFailure(operation: String, failure: Throwable, generation: Long) =
        logIpcFailure(operation, failure, generation, engineProcessId)

    override fun logIpcFailure(operation: String, failure: Throwable, generation: Long, processId: Int) {
        PersistentLoggers.warn(
            TAG,
            "operation=$operation stableCategory=ipc exceptionClass=${failure::class.java.simpleName} " +
                "sanitizedMessage=${LogSanitizer.sanitize(failure.message.orEmpty())} generation=$generation " +
                "processId=$processId profileId=${state.activeProfileId ?: "unknown"}",
        )
    }

    private fun unbindService(connection: ServiceConnection, operation: String) =
        unbindService(connection, operation, state.connectionGeneration.get(), engineProcessId)

    private fun unbindService(connection: ServiceConnection, operation: String, generation: Long) =
        unbindService(connection, operation, generation, engineProcessId)

    override fun unbindService(connection: ServiceConnection, operation: String, generation: Long, processId: Int) {
        runCatching { context.unbindService(connection) }.onFailure {
            logIpcFailure("unbindService.$operation", it, generation, processId)
        }
    }

    private companion object {
        const val TAG = "SingboxEngine"
        const val CONNECT_TIMEOUT_S = 15L
    }
}
