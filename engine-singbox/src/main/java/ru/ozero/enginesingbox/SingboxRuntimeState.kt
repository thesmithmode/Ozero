package ru.ozero.enginesingbox

import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicLong

/** State shared by the serialized engine lifecycle and its asynchronous Binder callbacks. */
internal class SingboxRuntimeState {
    @Volatile var manualSession: ManualProfileSession? = null

    @Volatile var runtimeIpv6Enabled = false

    @Volatile var proxy: ISingboxEngineProcess? = null

    @Volatile var serviceConn: ServiceConnection? = null

    @Volatile var engineBinder: IBinder? = null

    @Volatile var deathRecipient: IBinder.DeathRecipient? = null

    @Volatile var engineProcessId = -1

    @Volatile var pendingConfig: String? = null

    @Volatile var pendingSocksPort = 0

    @Volatile var chainMode = false

    @Volatile var pendingTunAutoSelect = false

    @Volatile var activeTunAutoSelect = false

    @Volatile var activeSocksPort = 0

    @Volatile var activeAutoSelect = false

    @Volatile var runtimeOwnerId: Long = 0

    @Volatile var pendingRuntimeOwnerId: Long = 0

    @Volatile var activeProfileId: Long? = null
    var unconfirmedStopProxy: ISingboxEngineProcess? = null

    @Volatile var retryStopConfirmed = true

    val bindLock = Any()
    val lifecycleMutex = Mutex()
    val lifecycleGeneration = AtomicLong(0)
    val connectionGeneration = AtomicLong(0)

    fun clearRuntimeState() {
        pendingConfig = null
        pendingTunAutoSelect = false
        pendingSocksPort = 0
        pendingRuntimeOwnerId = 0
        activeAutoSelect = false
        activeTunAutoSelect = false
        activeSocksPort = 0
        activeProfileId = null
    }

    fun isCurrentLifecycle(generation: Long): Boolean = lifecycleGeneration.get() == generation
}
