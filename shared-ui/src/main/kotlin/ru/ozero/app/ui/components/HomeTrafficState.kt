package ru.ozero.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

internal data class HomeSessionElapsedClock(val startMs: Long, val nowMs: () -> Long)

/** State shared by the Android and Desktop home traffic cards. */
class HomeTrafficState internal constructor() {
    var timeframe by mutableStateOf(TrafficTimeframe.M1)
    internal var nowMs by mutableLongStateOf(System.currentTimeMillis())
    private var elapsedSample by mutableStateOf<Pair<Long, Long>?>(null)

    fun sessionDurationMs(sessionStartMs: Long): Long =
        if (sessionStartMs > 0L) (nowMs - sessionStartMs).coerceAtLeast(0L) else 0L

    internal fun sessionDurationMs(sessionStartMs: Long, elapsedClock: HomeSessionElapsedClock?): Long {
        if (elapsedClock == null) return sessionDurationMs(sessionStartMs)
        val now = elapsedSample?.takeIf { it.first == elapsedClock.startMs }?.second ?: elapsedClock.nowMs()
        return (now - elapsedClock.startMs).coerceAtLeast(0L)
    }

    internal fun updateClock(elapsedClock: HomeSessionElapsedClock?) {
        if (elapsedClock == null) {
            elapsedSample = null
            nowMs = System.currentTimeMillis()
        } else {
            elapsedSample = elapsedClock.startMs to elapsedClock.nowMs()
        }
    }
}

@Composable
fun rememberHomeTrafficState(sessionStartMs: Long): HomeTrafficState = rememberHomeTrafficState(sessionStartMs, null)

@Composable
internal fun rememberHomeTrafficState(sessionStartMs: Long, elapsedClock: HomeSessionElapsedClock?): HomeTrafficState {
    val state = remember { HomeTrafficState() }
    val currentClock by rememberUpdatedState(elapsedClock)
    LaunchedEffect(sessionStartMs, elapsedClock?.startMs) {
        if (sessionStartMs <= 0L && elapsedClock == null) return@LaunchedEffect
        while (true) {
            state.updateClock(currentClock)
            delay(1_000)
        }
    }
    return state
}
