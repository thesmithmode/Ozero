package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.SubscriptionBalanceCallback
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal class UrnetworkSubscriptionBalance(
    private val deviceRef: AtomicReference<DeviceLocal?>,
    private val running: AtomicBoolean,
    private val controllerGeneration: AtomicLong,
    private val lifecycleMutex: Mutex,
) {
    private val subscriptionBalanceRef = AtomicReference<UrnetworkSdkBridge.SubscriptionBalanceSnapshot?>(null)

    fun clear() = subscriptionBalanceRef.set(null)

    suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot? {
        val generation = controllerGeneration.get()
        if (!running.get()) return subscriptionBalanceRef.get()
        val device = deviceRef.get() ?: return null
        val api = runCatching { device.api }.getOrNull() ?: run {
            PersistentLoggers.warn(TAG, "device.api is null - cannot fetch subscription balance")
            return null
        }
        val snapshot = withTimeoutOrNull(SUBSCRIPTION_BALANCE_TIMEOUT_MS) {
            suspendCancellableCoroutine<UrnetworkSdkBridge.SubscriptionBalanceSnapshot?> { cont ->
                val resumed = AtomicBoolean(false)
                val callback = subscriptionCallback(generation, cont, resumed)
                runCatching { api.subscriptionBalance(callback) }.onFailure {
                    if (resumed.compareAndSet(false, true)) {
                        PersistentLoggers.warn(TAG, "subscriptionBalance threw")
                        cont.resume(null)
                    }
                }
            }
        }
        return lifecycleMutex.withLock {
            if (generation != controllerGeneration.get() || !running.get()) return@withLock null
            if (snapshot != null) {
                subscriptionBalanceRef.set(snapshot)
                snapshot
            } else {
                val cached = subscriptionBalanceRef.get()
                PersistentLoggers.warn(TAG, "subscriptionBalance timeout or unavailable")
                cached
            }
        }
    }

    private fun subscriptionCallback(
        generation: Long,
        cont: CancellableContinuation<UrnetworkSdkBridge.SubscriptionBalanceSnapshot?>,
        resumed: AtomicBoolean,
    ): SubscriptionBalanceCallback = SubscriptionBalanceCallback { result, err ->
        if (!resumed.compareAndSet(false, true)) return@SubscriptionBalanceCallback
        if (generation != controllerGeneration.get() || !running.get()) {
            cont.resume(null)
            return@SubscriptionBalanceCallback
        }
        if (err != null || result == null) {
            PersistentLoggers.warn(TAG, "subscriptionBalance callback failed")
            cont.resume(null)
            return@SubscriptionBalanceCallback
        }
        val balance = runCatching { result.balanceByteCount }.getOrDefault(0L)
        val pending = runCatching { result.openTransferByteCount }.getOrDefault(0L)
        val startBalance = runCatching { result.startBalanceByteCount }.getOrDefault(0L)
        val sub = runCatching { result.currentSubscription }.getOrNull()
        val plan = runCatching { sub?.plan }.getOrNull()
        val store = runCatching { sub?.store }.getOrNull()
        val used = startBalance - balance - pending
        if (startBalance > DOUBLE_QUOTA_THRESHOLD_BYTES) {
            PersistentLoggers.warn(
                TAG,
                "subscriptionBalance quota threshold exceeded",
            )
        }
        cont.resume(
            UrnetworkSdkBridge.SubscriptionBalanceSnapshot(
                balanceBytes = balance,
                pendingBytes = pending,
                startBalanceBytes = startBalance,
                usedBytes = used,
                plan = plan,
                store = store,
            ),
        )
    }

    private companion object {
        const val TAG = "RealUrnetworkSdkBridge"
        const val SUBSCRIPTION_BALANCE_TIMEOUT_MS = 10_000L
        const val DOUBLE_QUOTA_THRESHOLD_BYTES = 50_000_000_000L
    }
}
