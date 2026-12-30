package ru.ozero.app.relay

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkJwtBootstrapper
import ru.ozero.engineurnetwork.UrnetworkProvideControlMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.setByClientJwt

@OptIn(ExperimentalCoroutinesApi::class)
abstract class UrnetworkRelayCoordinatorFixture {

    private lateinit var coordinatorScope: CoroutineScope

    protected lateinit var tunnelStateFlow: MutableStateFlow<TunnelState>
    protected lateinit var configStore: InMemoryUrnetworkConfigStore
    protected lateinit var bridge: FakeBridge
    protected lateinit var bootstrapper: FakeJwtBootstrapper
    protected lateinit var tunnelController: TunnelController
    protected lateinit var coordinator: UrnetworkRelayCoordinator

    @BeforeEach
    fun setUp() {
        tunnelStateFlow = MutableStateFlow(TunnelState.Idle)
        configStore = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(walletOverride = "test-wallet", provideEnabled = true),
        )
        bridge = FakeBridge()
        bootstrapper = FakeJwtBootstrapper()

        tunnelController = mockk()
        every { tunnelController.state } returns tunnelStateFlow
    }

    @AfterEach
    fun tearDown() {
        if (::coordinator.isInitialized) {
            coordinator.stop()
        }
    }

    protected fun setByClientJwt(value: String?) {
        configStore.inject { it.copy(byClientJwt = value) }
    }

    protected fun relayTest(
        networkMonitor: RelayNetworkMonitor? = null,
        relayLockManager: RelayLockManager? = null,
        pipeFactory: DummyPipeFactory = FakePipeFactory(),
        block: suspend TestScope.() -> Unit,
    ) = runTest(UnconfinedTestDispatcher()) {
        coordinatorScope = backgroundScope
        coordinator = UrnetworkRelayCoordinator(
            bridge = bridge,
            configStore = configStore,
            tunnelController = tunnelController,
            jwtBootstrapper = bootstrapper,
            networkMonitor = networkMonitor,
            relayLockManager = relayLockManager,
            pipeFactory = pipeFactory,
            scope = coordinatorScope,
        )
        coordinator.start()
        try {
            block()
        } finally {
            coordinator.stop()
        }
    }

    protected class FakeJwtBootstrapper : UrnetworkJwtBootstrapper {
        var calls = 0
        private var action: (suspend () -> UrnetworkJwtBootstrapper.Result)? = null

        fun onCallSetJwt(jwt: String, store: InMemoryUrnetworkConfigStore) {
            action = {
                store.setByClientJwt(jwt)
                UrnetworkJwtBootstrapper.Result.Acquired
            }
        }

        override suspend fun ensureClientJwt(): UrnetworkJwtBootstrapper.Result {
            calls++
            return action?.invoke() ?: UrnetworkJwtBootstrapper.Result.Failed("test failure")
        }
    }

    protected class FakePipeFactory(
        private val writeEnd: AutoCloseable = AutoCloseable {},
    ) : DummyPipeFactory {
        override fun create() = DummyPipeFactory.PipeHandle(42, writeEnd)
    }

    protected class RecordingPipe : AutoCloseable {
        var closeCalls = 0
        override fun close() {
            closeCalls++
        }
    }

    protected class FakeBridge : UrnetworkSdkBridge {
        var failStart = false
        var failAttach = false
        var failStop = false
        var failDiagnostics = false
        var failControls = false
        var startCalls = 0
        var stopCalls = 0
        var setProvidePausedCalls = 0
        var connectBestAvailableCalls = 0
        var lastProvidePaused: Boolean? = null
        var running = false
        var startResult: UrnetworkSdkBridge.StartResult = UrnetworkSdkBridge.StartResult.Success
        var attachResult: UrnetworkSdkBridge.AttachResult = UrnetworkSdkBridge.AttachResult.Success
        var attachTunCalls = 0
        var attachRelayTunCalls = 0
        var diagnosticsResult: String = "running=true"
        var lastControlMode: UrnetworkProvideControlMode? = null
        var lastNetworkMode: UrnetworkProvideNetworkMode? = null

        override suspend fun start(
            walletAddress: String,
            apiUrl: String,
            connectUrl: String,
            byClientJwt: String,
        ): UrnetworkSdkBridge.StartResult {
            startCalls++
            check(!failStart)
            return startResult
        }

        override suspend fun stop() {
            stopCalls++
            check(!failStop)
        }
        override fun isRunning() = running
        override suspend fun attachTun(tunFd: Int): UrnetworkSdkBridge.AttachResult {
            attachTunCalls++
            return attachResult
        }
        override suspend fun attachRelayTun(tunFd: Int): UrnetworkSdkBridge.AttachResult {
            attachRelayTunCalls++
            check(!failAttach)
            return attachResult
        }
        override fun connectTo(location: UrnetworkSdkBridge.LocationToken) = Unit
        override fun connectBestAvailable() {
            connectBestAvailableCalls++
        }
        override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? = null
        override fun openLocationsViewController(): com.bringyour.sdk.LocationsViewController? = null
        override fun setProvidePaused(paused: Boolean) {
            setProvidePausedCalls++
            lastProvidePaused = paused
            check(!failControls)
        }
        override fun setProvideControlMode(mode: UrnetworkProvideControlMode) {
            lastControlMode = mode
            check(!failControls)
        }
        override fun setProvideNetworkMode(mode: UrnetworkProvideNetworkMode) {
            lastNetworkMode = mode
            check(!failControls)
        }
        override fun isProvidePaused() = false
        override fun peerCount() = 0
        override fun unpaidByteCount() = 0L
        override fun fetchTransferStats() = Unit
        override suspend fun fetchSubscriptionBalance() = null
        override fun relayDiagnostics(): String {
            check(!failDiagnostics)
            return diagnosticsResult
        }
    }
}
