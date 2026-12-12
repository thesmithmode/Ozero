package ru.ozero.engineurnetwork

import android.util.Log
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.Sub
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicReference

internal class UrnetworkContractStatusListener {

    private val subRef = AtomicReference<Sub?>(null)

    @Volatile
    private var owner: Any? = null

    private val flow = MutableStateFlow(UrnetworkSdkBridge.ContractStatusSnapshot.UNKNOWN)

    val status: StateFlow<UrnetworkSdkBridge.ContractStatusSnapshot> = flow.asStateFlow()

    fun attach(device: DeviceLocal) {
        val session = Any()
        synchronized(this) { owner = session }
        refresh(device, session)
        runCatching {
            val sub = device.addContractStatusChangeListener { refresh(device, session) }
            subRef.set(sub)
            Log.i(TAG, "contractStatus listener attached")
        }.onFailure {
            PersistentLoggers.warn(TAG, "addContractStatusChangeListener threw: ${it.message}")
        }
    }

    fun detach() {
        synchronized(this) {
            owner = null
            flow.value = UrnetworkSdkBridge.ContractStatusSnapshot.UNKNOWN
        }
        subRef.getAndSet(null)?.also { sub ->
            runCatching { sub.close() }
                .onFailure { PersistentLoggers.warn(TAG, "contractStatus sub.close threw: ${it.message}") }
        }
    }

    private fun refresh(device: DeviceLocal, session: Any) {
        if (owner !== session) return
        val cs = runCatching { device.contractStatus }.getOrNull() ?: return
        val snapshot = UrnetworkSdkBridge.ContractStatusSnapshot(
            insufficientBalance = runCatching { cs.insufficientBalance }.getOrDefault(false),
            noPermission = runCatching { cs.noPermission }.getOrDefault(false),
            premium = runCatching { cs.premium }.getOrDefault(false),
        )
        synchronized(this) {
            if (owner !== session) return
            flow.value = snapshot
        }
        Log.i(
            TAG,
            "contractStatus insufficient=${snapshot.insufficientBalance} " +
                "noPerm=${snapshot.noPermission} premium=${snapshot.premium}",
        )
    }

    private companion object {
        const val TAG = "UrnetworkContractStatus"
    }
}
