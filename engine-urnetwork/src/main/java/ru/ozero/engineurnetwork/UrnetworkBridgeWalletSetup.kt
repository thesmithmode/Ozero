package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean

internal class UrnetworkBridgeWalletSetup(
    state: UrnetworkBridgeState,
    private val sharingTrafficLogged: AtomicBoolean,
    private val payoutWalletSetup: UrnetworkPayoutWalletSetup,
) {
    private val bridgeScope = state.bridgeScope
    private val controllerGeneration = state.controllerGeneration
    private val running = state.running
    private val deviceRef = state.deviceRef
    private val walletVcRef = state.walletVcRef
    private val unpaidBytes = state.unpaidBytes

    // Owned by lifecycleMutex; never let a deferred wallet setup outlive its session.
    var job: Job? = null

    fun startWalletSetup(device: DeviceLocal, walletAddress: String) {
        val generation = controllerGeneration.get()
        // The SDK operations belong on Main. Do not bounce through an IO
        // worker that could attempt to switch dispatchers after Stop.
        val job = bridgeScope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) {
            setupWalletControllerAndPipeline(device, walletAddress, generation)
        }
        this.job = job
        job.start()
    }

    private fun ownsWalletSetup(device: DeviceLocal, generation: Long): Boolean =
        running.get() && controllerGeneration.get() == generation && deviceRef.get() === device

    private suspend fun setupWalletControllerAndPipeline(
        device: DeviceLocal,
        walletAddress: String,
        generation: Long,
    ) {
        if (!ownsWalletSetup(device, generation)) return
        val walletVcStarted = runCatching {
            val walletVc = device.openWalletViewController() ?: return
            if (!ownsWalletSetup(device, generation)) {
                runCatching { walletVc.close() }
                return
            }
            walletVcRef.set(walletVc)
            walletVc.addUnpaidByteCountListener { ubc ->
                if (generation != controllerGeneration.get() || !running.get()) return@addUnpaidByteCountListener
                if (!unpaidBytes.record(generation, ubc)) return@addUnpaidByteCountListener
                if (ubc > 0L && sharingTrafficLogged.compareAndSet(false, true)) {
                    PersistentLoggers.debug(
                        TAG,
                        "relay sharing: traffic forwarded - accumulated_bytes=$ubc " +
                            "(peer consumed bandwidth, accumulator active)",
                    )
                }
            }
            walletVc.start()
            walletVc.fetchTransferStats()
            PersistentLoggers.debug(TAG, "node start: account controller opened - metrics listener attached")
            walletVc
        }.onFailure {
            PersistentLoggers.warn(TAG, "node start: account controller init threw: ${it.message}")
        }.getOrNull() ?: return
        val bound = payoutWalletSetup.configure(walletVcStarted, walletAddress)
        if (bound) {
            PersistentLoggers.debug(
                TAG,
                "relay sharing: endpoint bound - accumulator armed, traffic-forwarding ready",
            )
        } else {
            PersistentLoggers.warn(
                TAG,
                "relay sharing: endpoint deferred - accumulator pending registration, retry on next start",
            )
        }
    }
}

private const val TAG = "RealUrnetworkSdkBridge"
