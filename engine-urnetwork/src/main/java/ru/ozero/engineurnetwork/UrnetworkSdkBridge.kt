package ru.ozero.engineurnetwork

import com.bringyour.sdk.LocationsViewController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val UNKNOWN_CONTRACT_STATUS_FLOW: StateFlow<UrnetworkSdkBridge.ContractStatusSnapshot> =
    MutableStateFlow(UrnetworkSdkBridge.ContractStatusSnapshot.UNKNOWN).asStateFlow()

interface UrnetworkSdkBridge : UrnetworkLocationOperations, UrnetworkProvideOperations, UrnetworkTrafficMetrics {
    suspend fun start(
        walletAddress: String,
        apiUrl: String,
        connectUrl: String,
        byClientJwt: String,
    ): StartResult
    suspend fun stop()
    fun isRunning(): Boolean
    fun isStopConfirmed(): Boolean = !isRunning()
    suspend fun attachTun(tunFd: Int): AttachResult
    suspend fun attachRelayTun(tunFd: Int): AttachResult = attachTun(tunFd)

    fun openLocationsViewController(): LocationsViewController?
    suspend fun initDeviceForLocations(byClientJwt: String, walletAddress: String): Boolean = false
    fun isDeviceAvailable(): Boolean = false

    fun applyPerformanceProfile(windowType: UrnetworkWindowType, fixedIpSize: Boolean, allowDirect: Boolean = true) {}

    fun contractStatus(): StateFlow<ContractStatusSnapshot> = UNKNOWN_CONTRACT_STATUS_FLOW

    data class ContractStatusSnapshot(
        val insufficientBalance: Boolean,
        val noPermission: Boolean,
        val premium: Boolean,
    ) {
        companion object {
            val UNKNOWN = ContractStatusSnapshot(
                insufficientBalance = false,
                noPermission = false,
                premium = false,
            )
        }
    }

    interface LocationToken {
        val countryCode: String?
        val region: String?
            get() = null
        val city: String?
            get() = null
        val bestAvailable: Boolean
            get() = false
    }

    data class LocationInfo(
        val country: String?,
        val countryCode: String?,
        val name: String?,
    )

    data class AccountPointsSnapshot(
        val totalPoints: Double,
        val payoutPoints: Double,
        val referralPoints: Double,
        val reliabilityPoints: Double,
        val multiplierPoints: Double,
    )

    data class SubscriptionBalanceSnapshot(
        val balanceBytes: Long,
        val pendingBytes: Long,
        val startBalanceBytes: Long,
        val usedBytes: Long,
        val plan: String?,
        val store: String?,
    )

    data class RuntimeSnapshot(
        val connectionStatus: String? = null,
        val peers: Int = 0,
        val providerStateAdded: Long = 0L,
        val tunnelStarted: Boolean = false,
        val connectIssued: Boolean = false,
    )

    sealed class StartResult {
        data object Success : StartResult()
        data class Failed(val reason: String) : StartResult()
    }

    sealed class AttachResult {
        data object Success : AttachResult()
        data class Failed(val reason: String) : AttachResult()
    }
}

interface UrnetworkAccountMetrics {
    suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot?
    suspend fun fetchAccountPoints(): UrnetworkSdkBridge.AccountPointsSnapshot? = null
    suspend fun fetchNetworkReliability(): Double? = null
    suspend fun fetchReferralCount(): Long? = null
}

interface UrnetworkLocationOperations {
    fun connectTo(location: UrnetworkSdkBridge.LocationToken)
    fun connectBestAvailable()
    fun selectedLocation(): UrnetworkSdkBridge.LocationToken?
    fun selectedLocationInfo(): UrnetworkSdkBridge.LocationInfo? = null
    fun setPreferredLocation(selection: UrnetworkLocationSelection?) {}
    fun connectPreferredLocation() {}
    fun connectionStatus(): String? = null
    fun runtimeSnapshot(): UrnetworkSdkBridge.RuntimeSnapshot = UrnetworkSdkBridge.RuntimeSnapshot(
        connectionStatus = runCatching { connectionStatus() }.getOrNull(),
        peers = runCatching { peerCount() }.getOrDefault(0),
    )
    fun peerCount(): Int
}

interface UrnetworkProvideOperations {
    fun setProvidePaused(paused: Boolean)
    fun isProvidePaused(): Boolean
    fun setProvideControlMode(mode: UrnetworkProvideControlMode) {}
    fun setProvideNetworkMode(mode: UrnetworkProvideNetworkMode) {}
    fun relayDiagnostics(): String = "unavailable"
}

interface UrnetworkTrafficMetrics : UrnetworkAccountMetrics {
    fun unpaidByteCount(): Long
    fun unpaidByteCountSnapshot(): Long? = unpaidByteCount()
    fun fetchTransferStats()
}
