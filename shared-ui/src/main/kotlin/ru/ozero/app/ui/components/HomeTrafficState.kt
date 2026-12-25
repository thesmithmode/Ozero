package ru.ozero.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/** State shared by the Android and Desktop home traffic cards. */
class HomeTrafficState internal constructor() {
    var timeframe by mutableStateOf(TrafficTimeframe.M1)
    internal var nowMs by mutableLongStateOf(System.currentTimeMillis())

    fun sessionDurationMs(sessionStartMs: Long): Long =
        if (sessionStartMs > 0L) (nowMs - sessionStartMs).coerceAtLeast(0L) else 0L
}

@Composable
fun rememberHomeTrafficState(sessionStartMs: Long): HomeTrafficState {
    val state = remember { HomeTrafficState() }
    LaunchedEffect(sessionStartMs) {
        if (sessionStartMs <= 0L) return@LaunchedEffect
        while (true) {
            state.nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    return state
}
