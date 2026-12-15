package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopUserPreferences

@Composable
internal fun rememberDesktopWarpRuntimeSupport(
    platform: DesktopWarpPlatform = remember { DesktopWarpSupport.currentPlatform() },
    probe: () -> DesktopWarpRuntimeSupport = DesktopWarpSupport::current,
): DesktopWarpRuntimeSupport {
    if (platform != DesktopWarpPlatform.WINDOWS_X64) return remember { probe() }

    // The Windows broker can spend several seconds waiting for the named pipe.
    // Keep the result at the app root so switching screens never repeats the wait.
    val pending = remember {
        DesktopWarpRuntimeSupport(
            state = DesktopWarpRuntimeState.CHECKING,
            platform = platform,
            missingRequirements = emptyList(),
            connectionUnavailableReason = "Проверяем доступность службы WARP…",
        )
    }
    return produceState(pending) {
        value = withContext(Dispatchers.IO) { probe() }
    }.value
}

internal fun DesktopUserPreferences.awaitingWarpSupport(support: DesktopWarpRuntimeSupport): Boolean =
    support.state == DesktopWarpRuntimeState.CHECKING &&
        (
            manualEngineId?.let { it == DesktopEngineOption.WARP.name }
                ?: (DesktopEngineOption.WARP.name in engineAutoPriority)
            )
