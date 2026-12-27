package ru.ozero.app.ui.logs

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import ru.ozero.enginescore.RouteLogEvent

internal interface RouteEventSource {
    suspend fun clearBefore(cutoffNanos: Long)
    suspend fun read(): List<RouteLogEvent>
}

/** Accessed on the UI thread; pending clears survive screen disposal. */
internal class RouteEventSnapshots {
    val events = mutableStateOf<List<RouteLogEvent>>(emptyList())
    var generation: Long = 0
        private set
    private var pendingClear: Long? = null

    fun beginClear(cutoffNanos: Long) {
        generation++
        pendingClear = cutoffNanos
        events.value = emptyList()
    }

    fun finishClear(cutoffNanos: Long) {
        if (pendingClear == cutoffNanos) pendingClear = null
        generation++
    }

    fun invalidate() {
        generation++
        events.value = emptyList()
    }

    fun update(version: Long, snapshot: List<RouteLogEvent>) {
        if (version == generation && pendingClear == null) events.value = snapshot
    }

    suspend fun refresh(source: RouteEventSource?) {
        if (source == null) return
        try {
            pendingClear?.let { cutoff ->
                val version = generation
                source.clearBefore(cutoff)
                if (version != generation) return
                finishClear(cutoff)
            }
            if (pendingClear != null) return
            val version = generation
            update(version, source.read())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Retry on a subsequent poll; do not acknowledge a failed clear.
        }
    }
}

internal val routeEventSnapshots = RouteEventSnapshots()

internal val LocalRouteEventOverride = staticCompositionLocalOf<Pair<State<List<RouteLogEvent>>, () -> Unit>?> { null }
