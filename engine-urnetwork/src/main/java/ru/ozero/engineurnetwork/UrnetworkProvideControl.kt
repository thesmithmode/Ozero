package ru.ozero.engineurnetwork

import android.util.Log
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Sdk
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class UrnetworkProvideControl(
    private val deviceRef: AtomicReference<DeviceLocal?>,
    private val running: AtomicBoolean,
) {
    private inline fun guardedRun(label: String, block: () -> Unit) {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "$label skipped - bridge not running")
            return
        }
        runCatching(block).onFailure { PersistentLoggers.warn(TAG, "$label threw") }
    }

    fun setProvidePaused(paused: Boolean) = guardedRun("setProvidePaused($paused)") {
        deviceRef.get()?.providePaused = paused
        Log.i(TAG, "setProvidePaused paused=$paused OK")
    }

    fun isProvidePaused(): Boolean {
        if (!running.get()) return true
        return runCatching { deviceRef.get()?.providePaused ?: true }.getOrDefault(true)
    }

    fun setProvideControlMode(mode: UrnetworkProvideControlMode) =
        guardedRun("setProvideControlMode(${mode.rawValue})") {
            val device = deviceRef.get()
            device?.provideControlMode = mode.rawValue
            if (mode == UrnetworkProvideControlMode.ALWAYS) {
                device?.provideMode = Sdk.ProvideModePublic
                runCatching { device?.networkSpace?.asyncLocalState?.localState?.provideMode = Sdk.ProvideModePublic }
            }
            runCatching { device?.networkSpace?.asyncLocalState?.localState?.provideControlMode = mode.rawValue }
            Log.i(TAG, "setProvideControlMode mode=${mode.rawValue} OK")
        }

    fun setProvideNetworkMode(mode: UrnetworkProvideNetworkMode) =
        guardedRun("setProvideNetworkMode(${mode.rawValue})") {
            val device = deviceRef.get()
            if (device == null) {
                Log.i(TAG, "setProvideNetworkMode mode=${mode.rawValue} skipped - device=null")
                return@guardedRun
            }
            device.provideNetworkMode = mode.rawValue
            runCatching { device.networkSpace?.asyncLocalState?.localState?.provideNetworkMode = mode.rawValue }
            Log.i(TAG, "setProvideNetworkMode mode=${mode.rawValue} OK")
        }

    private companion object {
        const val TAG = "RealUrnetworkSdkBridge"
    }
}
