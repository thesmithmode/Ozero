package ru.ozero.engineurnetwork

import android.util.Log
import ru.ozero.enginescore.PersistentLoggers

internal class UrnetworkBridgeProvide(state: UrnetworkBridgeState) : UrnetworkProvideOperations {
    private val deviceRef = state.deviceRef
    private val running = state.running
    private val unpaidBytes = state.unpaidBytes
    private val provideControl = state.provideControl

    override fun setProvidePaused(paused: Boolean) = provideControl.setProvidePaused(paused)

    override fun isProvidePaused(): Boolean = provideControl.isProvidePaused()

    override fun setProvideControlMode(mode: UrnetworkProvideControlMode) =
        provideControl.setProvideControlMode(mode)

    override fun setProvideNetworkMode(mode: UrnetworkProvideNetworkMode) =
        provideControl.setProvideNetworkMode(mode)

    override fun relayDiagnostics(): String {
        val device = deviceRef.get() ?: return "device=null"
        return buildString {
            append("running=").append(running.get())
            append(" provideEnabled=").append(runCatching { device.provideEnabled }.getOrNull())
            append(" providePaused=").append(runCatching { device.providePaused }.getOrNull())
            append(" tunnelStarted=").append(runCatching { device.tunnelStarted }.getOrNull())
            append(" provideMode=").append(runCatching { device.provideMode }.getOrNull())
            append(" provideControlMode=").append(runCatching { device.provideControlMode }.getOrNull())
            append(" provideNetworkMode=").append(runCatching { device.provideNetworkMode }.getOrNull())
            append(" connectEnabled=").append(runCatching { device.connectEnabled }.getOrNull())
            append(" offline=").append(runCatching { device.offline }.getOrNull())
            append(" unpaidBytes=").append(unpaidBytes.sample ?: 0L)
        }
    }

    fun applyPerformanceProfile(
        windowType: UrnetworkWindowType,
        fixedIpSize: Boolean,
        allowDirect: Boolean,
    ) {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "applyPerformanceProfile skipped - bridge not running")
            return
        }
        val device = deviceRef.get() ?: return
        if (windowType == UrnetworkWindowType.AUTO && allowDirect) {
            runCatching { device.performanceProfile = null }
                .onFailure {
                    PersistentLoggers.warn(TAG, "applyPerformanceProfile reset threw: ${it.message}")
                }
            Log.i(TAG, "applyPerformanceProfile reset - AUTO+allowDirect uses SDK defaults")
            return
        }
        applyUrnetworkPerformanceProfile(device, windowType, fixedIpSize, allowDirect)
    }
}

internal class UrnetworkBridgeTraffic(state: UrnetworkBridgeState) : UrnetworkTrafficMetrics {
    private val running = state.running
    private val walletVcRef = state.walletVcRef
    private val unpaidBytes = state.unpaidBytes
    private val subscriptionBalance = state.subscriptionBalance
    private val apiHelper = state.apiHelper

    override fun unpaidByteCount(): Long = unpaidByteCountSnapshot() ?: 0L

    override fun unpaidByteCountSnapshot(): Long? = unpaidBytes.sample

    override fun fetchTransferStats() {
        if (!running.get()) return
        runCatching { walletVcRef.get()?.fetchTransferStats() }
            .onFailure { PersistentLoggers.warn(TAG, "fetchTransferStats threw: ${it.message}") }
    }

    override suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot? =
        subscriptionBalance.fetchSubscriptionBalance()
    override suspend fun fetchAccountPoints() = apiHelper.fetchAccountPoints()
    override suspend fun fetchNetworkReliability() = apiHelper.fetchNetworkReliability()
    override suspend fun fetchReferralCount() = apiHelper.fetchReferralCount()
}

private const val TAG = "RealUrnetworkSdkBridge"
