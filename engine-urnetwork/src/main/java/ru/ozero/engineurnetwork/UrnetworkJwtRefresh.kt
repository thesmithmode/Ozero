package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Sub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class UrnetworkJwtRefresh(
    private val bridgeScope: CoroutineScope,
    private val configStore: UrnetworkConfigStore?,
) {
    private val jwtRefreshSubRef = AtomicReference<Sub?>(null)
    private val jwtRefreshGeneration = AtomicLong(0L)
    private val jwtRefreshValueRef = AtomicReference<String?>(null)
    private val jwtRefreshPersistMutex = Mutex()

    fun attachJwtRefreshListener(device: DeviceLocal, currentJwt: String, source: String) {
        val generation = jwtRefreshGeneration.incrementAndGet()
        jwtRefreshValueRef.set(currentJwt)
        closeJwtRefreshListener(jwtRefreshSubRef.getAndSet(null))
        val sub = runCatching {
            device.addJwtRefreshListener { newJwt ->
                if (jwtRefreshGeneration.get() != generation) return@addJwtRefreshListener
                if (newJwt.isBlank()) return@addJwtRefreshListener
                val previous = jwtRefreshValueRef.getAndSet(newJwt)
                if (previous == newJwt) return@addJwtRefreshListener
                bridgeScope.launch(NonCancellable) {
                    jwtRefreshPersistMutex.withLock {
                        if (jwtRefreshGeneration.get() != generation || jwtRefreshValueRef.get() != newJwt) {
                            return@withLock
                        }
                        runCatching { configStore?.setByClientJwt(newJwt) }
                            .onFailure {
                                jwtRefreshValueRef.compareAndSet(newJwt, previous)
                                PersistentLoggers.warn(TAG, "$source: credential refresh persist threw")
                            }
                    }
                }
            }
        }.getOrElse {
            PersistentLoggers.warn(TAG, "$source: credential refresh listener threw")
            return
        }
        jwtRefreshSubRef.getAndSet(sub)?.also { previous -> runCatching { previous.close() } }
    }

    fun invalidateJwtRefreshListener(): Sub? {
        jwtRefreshGeneration.incrementAndGet()
        return jwtRefreshSubRef.getAndSet(null)
    }

    fun closeJwtRefreshListener(sub: Sub?) {
        sub?.also { owned ->
            runCatching { owned.close() }
                .onFailure { PersistentLoggers.warn(TAG, "credential refresh listener close threw") }
        }
    }

    private companion object {
        const val TAG = "RealUrnetworkSdkBridge"
    }
}
