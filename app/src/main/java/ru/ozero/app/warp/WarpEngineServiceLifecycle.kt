package ru.ozero.app.warp

import ru.ozero.enginewarp.WarpEngineServiceActions

/** Keeps Android service command decisions independent of notification and process APIs. */
internal class WarpEngineServiceLifecycle(
    private val startSession: () -> Boolean,
    private val requestShutdown: () -> Unit,
    private val leaveForeground: () -> Unit,
    private val stopSelf: (Int?) -> Unit,
    private val notSticky: Int,
) {
    fun onStartCommand(action: String?, startId: Int): Int = when (action) {
        WarpEngineServiceActions.START_SESSION -> {
            val started = try {
                startSession()
            } catch (_: Exception) {
                false
            }
            if (!started) stopSelf(null)
            notSticky
        }
        WarpEngineServiceActions.STOP_SESSION -> {
            requestShutdown()
            leaveForeground()
            stopSelf(startId)
            notSticky
        }
        else -> {
            stopSelf(startId)
            notSticky
        }
    }

    fun onClientDisconnected() {
        requestShutdown()
        leaveForeground()
        stopSelf(null)
    }

    fun onServiceDestroyed() {
        requestShutdown()
        leaveForeground()
    }
}
