package ru.ozero.engineurnetwork

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.auth.ClientJwtResult
import ru.ozero.engineurnetwork.auth.GuestJwtResult
import ru.ozero.engineurnetwork.auth.UrnetworkAuthService
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal val urnetworkContractBaseConfig = EngineConfig.Urnetwork(jwtToken = "")

internal fun urnetworkContractEngine(
    override: String? = null,
    byJwt: String? = null,
    byClientJwt: String? = null,
    provideEnabled: Boolean = false,
    bridge: FakeUrnetworkSdkBridge = FakeUrnetworkSdkBridge(),
    authService: FakeAuthService = FakeAuthService(),
): Triple<EngineUrnetwork, FakeUrnetworkSdkBridge, InMemoryUrnetworkConfigStore> {
    val store = InMemoryUrnetworkConfigStore(
        UrnetworkConfig(
            walletOverride = override,
            byJwt = byJwt,
            byClientJwt = byClientJwt,
            provideEnabled = provideEnabled,
        ),
    )
    return Triple(
        EngineUrnetwork(store, bridge, RealUrnetworkJwtBootstrapper(store, authService, null)),
        bridge,
        store,
    )
}

internal class FakeAuthService(
    private val jwt: String = "fake.jwt",
    private val clientJwt: String = "fake.cjwt",
    private val guestError: String? = null,
    private val clientError: String? = null,
) : UrnetworkAuthService {
    var acquireGuestCalls: Int = 0
    var acquireClientCalls: Int = 0
    var acquireClientByJwt: String? = null
    override suspend fun acquireGuestJwt(): GuestJwtResult {
        acquireGuestCalls++
        return guestError?.let { GuestJwtResult.Error(it) } ?: GuestJwtResult.Success(jwt)
    }
    override suspend fun acquireClientJwt(byJwt: String): ClientJwtResult {
        acquireClientCalls++
        acquireClientByJwt = byJwt
        return clientError?.let { ClientJwtResult.Error(it) } ?: ClientJwtResult.Success(clientJwt)
    }
}

internal class FakeUrnetworkSdkBridge(
    private val startResult: UrnetworkSdkBridge.StartResult = UrnetworkSdkBridge.StartResult.Success,
) : UrnetworkSdkBridge {
    var locationInfoResult: UrnetworkSdkBridge.LocationInfo? = null
    var startCalls: Int = 0
    var stopCalls: Int = 0
    var lastWallet: String? = null
    var lastApi: String? = null
    var lastConnect: String? = null
    var lastByClientJwt: String? = null
    private var running = false

    override suspend fun start(
        walletAddress: String,
        apiUrl: String,
        connectUrl: String,
        byClientJwt: String,
    ): UrnetworkSdkBridge.StartResult {
        startCalls++
        lastWallet = walletAddress
        lastApi = apiUrl
        lastConnect = connectUrl
        lastByClientJwt = byClientJwt
        if (startResult is UrnetworkSdkBridge.StartResult.Success) running = true
        return startResult
    }

    override suspend fun stop() {
        stopCalls++
        running = false
    }

    override fun isRunning(): Boolean = running

    var attachTunCalls: Int = 0
    var lastAttachFd: Int? = null
    override suspend fun attachTun(tunFd: Int): UrnetworkSdkBridge.AttachResult {
        attachTunCalls++
        lastAttachFd = tunFd
        return UrnetworkSdkBridge.AttachResult.Success
    }

    var selectedLocationResult: UrnetworkSdkBridge.LocationToken? = null

    override fun connectTo(location: UrnetworkSdkBridge.LocationToken) = Unit
    override fun connectBestAvailable() = Unit
    override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? = selectedLocationResult
    override fun selectedLocationInfo(): UrnetworkSdkBridge.LocationInfo? = locationInfoResult
    override fun openLocationsViewController(): com.bringyour.sdk.LocationsViewController? = null
    var lastProvidePaused: Boolean? = null
    override fun setProvidePaused(paused: Boolean) {
        lastProvidePaused = paused
    }
    override fun isProvidePaused(): Boolean = true
    override fun peerCount(): Int = 0
    override fun unpaidByteCount(): Long = 0L
    override fun fetchTransferStats() = Unit
    override suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot? = null
    var lastAppliedWindowType: UrnetworkWindowType? = null
    var lastAppliedFixedIp: Boolean? = null
    var lastAppliedAllowDirect: Boolean? = null
    override fun applyPerformanceProfile(
        windowType: UrnetworkWindowType,
        fixedIpSize: Boolean,
        allowDirect: Boolean,
    ) {
        lastAppliedWindowType = windowType
        lastAppliedFixedIp = fixedIpSize
        lastAppliedAllowDirect = allowDirect
    }
    var lastPreferredLocation: UrnetworkLocationSelection? = null
    var preferredLocationCalls: Int = 0
    override fun setPreferredLocation(selection: UrnetworkLocationSelection?) {
        preferredLocationCalls++
        lastPreferredLocation = selection
    }
}
