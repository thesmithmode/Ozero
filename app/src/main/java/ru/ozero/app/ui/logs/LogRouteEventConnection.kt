package ru.ozero.app.ui.logs

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.decodeRouteLogEvent
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.singboxprocess.SingboxEngineService

internal class LogRouteEventConnection(
    private val context: Context,
    private val snapshots: RouteEventSnapshots,
) : ServiceConnection {
    private var bound = false
    private var died = false
    private var remote: ISingboxEngineProcess? = null

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        snapshots.invalidate()
        remote = ISingboxEngineProcess.Stub.asInterface(binder)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        remote = null
        snapshots.invalidate()
    }

    override fun onBindingDied(name: ComponentName?) {
        onServiceDisconnected(name)
        died = true
    }

    suspend fun poll() {
        if (died && bound) {
            release()
            bound = false
            died = false
        }
        if (!bound) bound = bind()
        snapshots.refresh(remote?.let(::BinderRouteEventSource))
    }

    fun close() {
        if (bound) release()
        bound = false
        remote = null
        snapshots.invalidate()
    }

    private fun bind(): Boolean {
        val intent = Intent(context, SingboxEngineService::class.java)
        val accepted = try {
            context.bindService(intent, this, 0)
        } catch (_: SecurityException) {
            false
        }
        // A failed bind can still register the local dispatcher.
        if (!accepted) release()
        return accepted
    }

    private fun release() {
        try {
            context.unbindService(this)
        } catch (_: IllegalArgumentException) {
            // The framework has no dispatcher to release.
        }
    }
}

private class BinderRouteEventSource(private val process: ISingboxEngineProcess) : RouteEventSource {
    override suspend fun clearBefore(cutoffNanos: Long) = withContext(Dispatchers.IO) {
        process.clearRouteEventsBefore(cutoffNanos)
    }

    override suspend fun read(): List<RouteLogEvent> = withContext(Dispatchers.IO) {
        process.routeEvents.mapNotNull(::decodeRouteLogEvent)
    }
}
