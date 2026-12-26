package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopUserPreferences

internal data class DesktopWarpProbe(
    val platform: DesktopWarpPlatform,
    val isSystemProbe: Boolean = false,
    val inspect: () -> DesktopWarpRuntimeSupport,
)

internal val LocalDesktopWarpProbe = staticCompositionLocalOf {
    DesktopWarpProbe(DesktopWarpSupport.currentPlatform(), isSystemProbe = true, inspect = DesktopWarpSupport::current)
}

@Composable
internal fun rememberDesktopWarpRuntimeSupport(
    platform: DesktopWarpPlatform = LocalDesktopWarpProbe.current.platform,
    retryGeneration: Int = 0,
    probe: () -> DesktopWarpRuntimeSupport = LocalDesktopWarpProbe.current.inspect,
): DesktopWarpRuntimeSupport {
    if (platform != DesktopWarpPlatform.WINDOWS_X64 && retryGeneration == 0) {
        return remember(platform) { probe() }
    }

    val isSystemProbe = LocalDesktopWarpProbe.current.isSystemProbe
    // The Windows broker can spend several seconds waiting for the named pipe.
    // Keep the result at the app root so switching screens never repeats the wait.
    val pending = remember(platform) {
        DesktopWarpRuntimeSupport(
            state = DesktopWarpRuntimeState.CHECKING,
            platform = platform,
            missingRequirements = emptyList(),
            connectionUnavailableReason = "Проверяем доступность службы WARP…",
        )
    }
    return key(platform, retryGeneration) {
        produceState(pending) {
            value = if (platform == DesktopWarpPlatform.WINDOWS_X64 && isSystemProbe) {
                runInterruptible(Dispatchers.IO) { windowsWarpProbeWorker.inspect(probe) }
            } else {
                withContext(Dispatchers.IO) { probe() }
            }
        }.value
    }
}

internal fun DesktopUserPreferences.effectiveManualEngineId(selected: String? = manualEngineId): String? =
    if (selected == "WARP" || selected == "MASQUE") warpTransportId else selected

internal fun DesktopUserPreferences.awaitingWarpSupport(support: DesktopWarpRuntimeSupport): Boolean =
    support.state == DesktopWarpRuntimeState.CHECKING &&
        (
            effectiveManualEngineId()?.let { it == DesktopEngineOption.WARP.name }
                ?: (DesktopEngineOption.WARP.name in engineAutoPriority)
            )
