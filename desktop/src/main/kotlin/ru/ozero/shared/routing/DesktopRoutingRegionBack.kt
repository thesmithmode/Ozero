package ru.ozero.shared.routing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

internal val LocalRoutingRegionBack = staticCompositionLocalOf<DesktopRoutingRegionBack?> { null }

/** Handle Escape within the picker, including its opening button when focus moves back to it. */
internal class DesktopRoutingRegionBack {
    var dismiss by mutableStateOf<(() -> Unit)?>(null)

    fun handle(event: KeyEvent): Boolean {
        val close = dismiss ?: return false
        if (event.key != Key.Escape || event.type != KeyEventType.KeyUp) return false
        close()
        return true
    }
}

@Composable
internal fun RoutingRegionBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val host = LocalRoutingRegionBack.current ?: return
    if (!enabled) return
    val currentBack by rememberUpdatedState(onBack)
    DisposableEffect(host) {
        host.dismiss = { currentBack() }
        onDispose { host.dismiss = null }
    }
}
