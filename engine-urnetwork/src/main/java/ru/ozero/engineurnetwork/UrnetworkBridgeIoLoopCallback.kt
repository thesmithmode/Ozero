package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.IoLoopDoneCallback
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal class UrnetworkBridgeIoLoopCallback(
    private val deviceRef: AtomicReference<DeviceLocal?>,
    private val running: AtomicBoolean,
    private val tunnelStartedRef: AtomicBoolean,
    private val connectIssuedRef: AtomicBoolean,
    private val pendingLoopCompletion: AtomicInteger,
    private val closeDevice: (DeviceLocal) -> Unit,
    private val onIoLoopDied: (String) -> Unit,
) {
    fun create(capturedDevice: DeviceLocal, ended: AtomicBoolean): IoLoopDoneCallback {
        return IoLoopDoneCallback {
            if (!ended.compareAndSet(false, true)) return@IoLoopDoneCallback
            try {
                PersistentLoggers.info(TAG, "IoLoop done - tunnel ended")
                if (!deviceRef.compareAndSet(capturedDevice, null)) {
                    return@IoLoopDoneCallback closeDevice(capturedDevice)
                }
                val wasRunning = running.compareAndSet(true, false)
                tunnelStartedRef.set(false)
                connectIssuedRef.set(false)
                closeDevice(capturedDevice)
                if (wasRunning) {
                    PersistentLoggers.error(
                        TAG,
                        "IoLoop ended unexpectedly - Go runtime crash in URnetwork SDK",
                    )
                    runCatching { onIoLoopDied("io-loop-ended") }
                }
            } finally {
                pendingLoopCompletion.decrementAndGet()
            }
        }
    }
}

private const val TAG = "RealUrnetworkSdkBridge"
