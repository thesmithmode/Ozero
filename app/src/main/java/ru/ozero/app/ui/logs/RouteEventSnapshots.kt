package ru.ozero.app.ui.logs

import androidx.compose.runtime.mutableStateOf
import ru.ozero.enginescore.RouteLogEvent

/** Accessed on the UI thread; poll results may arrive after a clear. */
internal class RouteEventSnapshots {
    val events = mutableStateOf<List<RouteLogEvent>>(emptyList())
    var generation: Long = 0
        private set
    private var pendingClears = 0

    fun beginClear() {
        generation++
        pendingClears++
        events.value = emptyList()
    }

    fun finishClear() {
        pendingClears--
        generation++
    }

    fun update(version: Long, snapshot: List<RouteLogEvent>) {
        if (version == generation && pendingClears == 0) events.value = snapshot
    }
}
