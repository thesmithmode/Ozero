package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import java.util.concurrent.CountDownLatch
import ru.ozero.enginescore.PersistentLoggers

internal class SingboxServiceConnection(
    private val connectionId: Long,
    private val latch: CountDownLatch,
    private val host: Host,
) : ServiceConnection {
    interface Host {
        val bindLock: Any
        var proxy: ISingboxEngineProcess?
        var engineBinder: IBinder?
        var deathRecipient: IBinder.DeathRecipient?
        var engineProcessId: Int
        var serviceConn: ServiceConnection?
        fun isCurrentConnection(generation: Long, connection: ServiceConnection): Boolean
        fun invalidateLifecycle()
        fun clearRuntimeState()
        fun releaseDisconnectedSession()
        fun logProcessExit(processId: Int)
        fun unlinkDeath()
        fun unbindService(connection: ServiceConnection, operation: String, generation: Long, processId: Int)
        fun logIpcFailure(operation: String, failure: Throwable, generation: Long, processId: Int)
        fun onProcessDied()
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!host.isCurrentConnection(connectionId, this)) return
        val connection = this
        val process = ISingboxEngineProcess.Stub.asInterface(binder)
        val connectedProcessId = runCatching { process?.processId() ?: -1 }.getOrElse {
            host.logIpcFailure("processId", it, connectionId, -1)
            -1
        }
        val recipient = IBinder.DeathRecipient {
            synchronized(host.bindLock) {
                if (!host.isCurrentConnection(connectionId, connection)) return@synchronized
                host.proxy = null
                host.engineBinder = null
                host.invalidateLifecycle()
                host.clearRuntimeState()
                host.releaseDisconnectedSession()
                host.logProcessExit(connectedProcessId)
                host.engineProcessId = -1
                val ref = host.serviceConn
                host.serviceConn = null
                if (ref != null) host.unbindService(ref, "binderDeath", connectionId, connectedProcessId)
                PersistentLoggers.warn(TAG, "SingboxEngineService binder died — :engine_singbox crash")
                runCatching { host.onProcessDied() }.onFailure {
                    host.logIpcFailure("onProcessDied", it, connectionId, connectedProcessId)
                }
            }
        }
        synchronized(host.bindLock) {
            if (!host.isCurrentConnection(connectionId, this)) return
            host.proxy = process
            host.engineBinder = binder
            host.engineProcessId = connectedProcessId
            host.deathRecipient = recipient
            if (runCatching { binder.linkToDeath(recipient, 0) }.onFailure {
                    host.logIpcFailure("linkToDeath", it, connectionId, connectedProcessId)
                }.isFailure
            ) {
                recipient.binderDied()
                latch.countDown()
                return
            }
            latch.countDown()
        }
        PersistentLoggers.debug(TAG, "SingboxEngineService connected")
    }

    override fun onNullBinding(name: ComponentName) {
        latch.countDown()
    }

    override fun onServiceDisconnected(name: ComponentName) {
        handleDisconnect("serviceDisconnected", "SingboxEngineService disconnected — system unbind")
    }

    override fun onBindingDied(name: ComponentName?) {
        handleDisconnect("bindingDied", "SingboxEngineService binding died")
    }

    private fun handleDisconnect(operation: String, message: String) {
        synchronized(host.bindLock) {
            if (!host.isCurrentConnection(connectionId, this)) return@synchronized
            host.proxy = null
            host.engineBinder = null
            host.invalidateLifecycle()
            host.clearRuntimeState()
            host.releaseDisconnectedSession()
            host.logProcessExit(host.engineProcessId)
            host.engineProcessId = -1
            host.unlinkDeath()
            val ref = host.serviceConn
            host.serviceConn = null
            if (ref != null) host.unbindService(ref, operation, connectionId, host.engineProcessId)
            latch.countDown()
            PersistentLoggers.warn(TAG, message)
            runCatching { host.onProcessDied() }.onFailure {
                host.logIpcFailure("onProcessDied", it, connectionId, host.engineProcessId)
            }
        }
    }

    private companion object {
        const val TAG = "SingboxEngine"
    }
}
