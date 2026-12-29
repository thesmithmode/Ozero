package ru.ozero.engineurnetwork

import android.util.Log
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.PerformanceProfile
import com.bringyour.sdk.Sdk
import com.bringyour.sdk.WindowSizeSettings
import ru.ozero.enginescore.PersistentLoggers

internal fun applyUrnetworkPerformanceProfile(
    device: DeviceLocal,
    windowType: UrnetworkWindowType,
    fixedIpSize: Boolean,
    allowDirect: Boolean,
) {
    runCatching {
        val profile = PerformanceProfile()
        profile.windowType = when (windowType) {
            UrnetworkWindowType.QUALITY -> Sdk.WindowTypeQuality
            UrnetworkWindowType.SPEED -> Sdk.WindowTypeSpeed
            UrnetworkWindowType.AUTO -> Sdk.WindowTypeQuality
        }
        val sizes = WindowSizeSettings()
        sizes.windowSizeMin = if (fixedIpSize) 1 else 2
        sizes.windowSizeMax = if (fixedIpSize) 1L else WINDOW_SIZE_MAX_EXPERIMENTAL
        profile.windowSize = sizes
        profile.allowDirect = allowDirect
        device.performanceProfile = profile
        Log.i(
            TAG,
            "applyPerformanceProfile windowType=${windowType.rawValue} fixedIp=$fixedIpSize " +
                "allowDirect=$allowDirect OK",
        )
    }.onFailure {
        PersistentLoggers.warn(TAG, "applyPerformanceProfile threw: ${it.message}")
    }
}

private const val TAG = "RealUrnetworkSdkBridge"
private const val WINDOW_SIZE_MAX_EXPERIMENTAL = 6L
