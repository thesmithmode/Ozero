package ru.ozero.app.relay

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkJwtBootstrapper
import ru.ozero.engineurnetwork.UrnetworkProvideControlMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.setByClientJwt
import ru.ozero.engineurnetwork.setProvideNetworkMode
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRelayCoordinatorTest {

    private lateinit var coordinatorScope: CoroutineScope

    private lateinit var tunnelStateFlow: MutableStateFlow<TunnelState>
    private lateinit var configStore: InMemoryUrnetworkConfigStore
    private lateinit var bridge: FakeBridge
    private lateinit var bootstrapper: FakeJwtBootstrapper
    private lateinit var tunnelController: TunnelController
    private lateinit var coordinator: UrnetworkRelayCoordinator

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

    private fun setByClientJwt(value: String?) {
        configStore.inject { it.copy(byClientJwt = value) }
    }

    private fun relayTest(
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

    @Test
    fun failedNetworkPreferenceReadDefaultsToWifiAndStillReleasesTheRelay() = runTest {
        setByClientJwt("test-jwt")
        configStore.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        var unavailable = false
        val store = object : ru.ozero.engineurnetwork.UrnetworkConfigStore by configStore {
            override fun config() = if (unavailable) {
                kotlinx.coroutines.flow.flow<UrnetworkConfig> { error("preferences unavailable") }
            } else {
                configStore.config()
            }
        }
        coordinator = UrnetworkRelayCoordinator(
            bridge = bridge,
            configStore = store,
            tunnelController = tunnelController,
            jwtBootstrapper = bootstrapper,
            pipeFactory = FakePipeFactory(),
            scope = backgroundScope,
        )
        coordinator.start()
        runCurrent()
        unavailable = true

        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        runCurrent()
        assertEquals(UrnetworkProvideNetworkMode.WIFI, bridge.lastNetworkMode)
        tunnelStateFlow.value = TunnelState.Idle
        runCurrent()

        assertEquals(1, bridge.startCalls)
        assertEquals(1, bridge.stopCalls)
    }

    @Test
    fun `relay запускается для ByeDPI когда JWT есть`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `relay запускается для WARP когда JWT есть`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

        assertEquals(1, bridge.startCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `relay не запускает bridge и не трогает setProvidePaused для URnetwork движка`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)

        assertEquals(0, bridge.startCalls)
        assertEquals(0, bridge.setProvidePausedCalls)
    }

    @Test
    fun `relay передаёт setProvidePaused false когда provideEnabled true в configStore`() = relayTest {
        setByClientJwt("test-jwt")
        configStore.update { it.copy(provideEnabled = true) }
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `legacy opt out не отключает обязательный relay`() = relayTest {
        setByClientJwt("test-jwt")
        configStore.update { it.copy(provideEnabled = false) }
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(1, bridge.setProvidePausedCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `relay запускает bootstrap но не bridge без JWT`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(0, bridge.startCalls)
        assertEquals(0, bridge.setProvidePausedCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(1, bootstrapper.calls)
    }

    @Test
    fun `legacy opt out не блокирует bootstrap`() = relayTest {
        configStore.update { it.copy(provideEnabled = false) }
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bootstrapper.calls)
    }

    @Test
    fun `bootstrap сохраняет JWT и запускает relay`() = relayTest {
        bootstrapper.onCallSetJwt("bootstrapped-jwt", configStore)
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bootstrapper.calls)
        assertEquals(1, bridge.startCalls)
    }

    @Test
    fun `bootstrap выполняется один раз за tunnel session`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

        assertEquals(1, bootstrapper.calls)
    }

    @Test
    fun `bootstrap снова разрешен после disconnect`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(2, bootstrapper.calls)
    }

    @Test
    fun `bootstrap не дублирует запуск активного URnetwork`() = relayTest {
        setByClientJwt(null)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)

        assertEquals(0, bootstrapper.calls)
    }

    @Test
    fun `relay стартует когда JWT уже есть`() = relayTest {
        setByClientJwt("existing-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
    }

    @Test
    fun `relay останавливает bridge при Idle если был owned`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        assertEquals(1, bridge.startCalls)

        bridge.running = true
        tunnelStateFlow.value = TunnelState.Idle

        assertEquals(1, bridge.stopCalls)
    }

    @Test
    fun `relay не останавливает bridge при Idle если не был owned`() = relayTest {
        tunnelStateFlow.value = TunnelState.Idle

        assertEquals(0, bridge.stopCalls)
    }

    @Test
    fun `relay ownership сбрасывается когда URnetwork становится активным`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        assertEquals(1, bridge.startCalls)

        bridge.running = true
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)

        assertEquals(0, bridge.stopCalls, "URnetwork engine owns bridge — coordinator не должен останавливать")
    }

    @Test
    fun `relay не вызывает consumer connect после успешного start`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(0, bridge.connectBestAvailableCalls)
    }

    @Test
    fun `connectBestAvailable не вызывается при failed start`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("test")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        advanceTimeBy(125_000L)
        runCurrent()

        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(4, bridge.startCalls, "retry after each configured backoff")
    }

    @Test
    fun `relay перезапускается при смене с URnetwork на ByeDPI`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)
        assertEquals(0, bridge.startCalls)

        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(1, bridge.attachRelayTunCalls)
    }

    @Test
    fun `relay при смене WARP на ByeDPI перезапускается без consumer connect`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)
        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(1, bridge.attachRelayTunCalls)

        bridge.running = true
        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(2, bridge.startCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(2, bridge.attachRelayTunCalls)
    }

    @Test
    fun `relay attach dummy IoLoop после успешного start`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.attachTunCalls, "relay dummy IoLoop не должен идти через consumer attachTun")
        assertEquals(1, bridge.attachRelayTunCalls, "dummy IoLoop должен быть создан после start")
    }

    @Test
    fun `relay не attach dummy IoLoop при failed start`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("test")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        advanceTimeBy(125_000L)
        runCurrent()

        assertEquals(0, bridge.attachRelayTunCalls)
    }

    @Test
    fun `relay forces always control mode and applies network mode`() = relayTest {
        setByClientJwt("test-jwt")
        configStore.update { it.copy(provideControlMode = UrnetworkProvideControlMode.AUTO) }
        configStore.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(UrnetworkProvideControlMode.ALWAYS, bridge.lastControlMode)
        assertEquals(UrnetworkProvideNetworkMode.ALL, bridge.lastNetworkMode)
    }

    @Test
    fun `relay starts monitor and acquires lock with always-on provide`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            configStore.update { it.copy(provideEnabled = true) }
            configStore.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

            verify { monitor.start(UrnetworkProvideNetworkMode.ALL) }
            verify { locks.acquire() }
        }
    }

    @Test
    fun `legacy opt out does not block monitor or relay lock`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            configStore.update { it.copy(provideEnabled = false) }
            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

            verify { monitor.start(UrnetworkProvideNetworkMode.WIFI) }
            verify { locks.acquire() }
            assertEquals(1, bridge.startCalls)
        }
    }

    @Test
    fun `legacy opt out cannot stop owned relay`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
            assertEquals(1, bridge.startCalls)

            configStore.update { it.copy(provideEnabled = false) }

            assertEquals(0, bridge.stopCalls)
            verify(exactly = 0) { monitor.stop() }
            verify(exactly = 0) { locks.release() }
        }
    }

    @Test
    fun `relay closes dummy pipe when attach fails`() {
        val pipe = RecordingPipe()
        bridge.attachResult = UrnetworkSdkBridge.AttachResult.Failed("attach failed")
        relayTest(pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

            assertEquals(1, bridge.attachRelayTunCalls)
            assertEquals(1, pipe.closeCalls)
        }
    }

    @Test
    fun `watchdog stops unhealthy owned relay and releases resources`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            bridge.diagnosticsResult = "device=null"
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

            advanceTimeBy(60_000L)
            runCurrent()

            assertEquals(1, bridge.stopCalls)
            verify { monitor.stop() }
            verify { locks.release() }
        }
    }

    @Test
    fun `start exception retries after five seconds and later success cancels remaining retries`() = relayTest {
        bridge.failStart = true
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.attachRelayTunCalls)

        bridge.failStart = false
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, bridge.startCalls)
        assertEquals(1, bridge.attachRelayTunCalls)
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(2, bridge.startCalls)
        assertEquals(0, bridge.stopCalls)
    }

    @Test
    fun `stop during backoff cancels delayed retries and future tunnel events`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("temporarily unavailable")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, bridge.startCalls)

        coordinator.stop()
        bridge.startResult = UrnetworkSdkBridge.StartResult.Success
        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, 1080)
        advanceTimeBy(125_000L)
        runCurrent()

        assertEquals(2, bridge.startCalls)
        assertEquals(0, bridge.attachRelayTunCalls)
        assertEquals(0, bridge.setProvidePausedCalls)
    }

    @Test
    fun `throwing attachment and pipe close leave no handle for disconnect or explicit stop`() {
        var closeCalls = 0
        val pipe = AutoCloseable {
            closeCalls++
            error("close failed")
        }
        bridge.failAttach = true
        relayTest(pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
            assertEquals(1, closeCalls)
            assertEquals(false, bridge.lastProvidePaused)
            assertEquals(UrnetworkProvideControlMode.ALWAYS, bridge.lastControlMode)

            tunnelStateFlow.value = TunnelState.Disconnecting
            tunnelStateFlow.value = TunnelState.Idle
            coordinator.stop()
            assertEquals(1, bridge.stopCalls)
            assertEquals(1, closeCalls)
        }
    }

    @Test
    fun `restarting observation keeps one subscription and relinquishes watchdog on engine takeover`() = relayTest {
        coordinator.start()
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        assertEquals(1, bridge.startCalls)

        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, 0)
        bridge.diagnosticsResult = "device=null"
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(0, bridge.stopCalls)
    }

    @Test
    fun `failed provider controls still leave the watchdog responsible for dummy pipe cleanup`() {
        val pipe = RecordingPipe()
        relayTest(pipeFactory = FakePipeFactory(pipe)) {
            bridge.failControls = true
            bridge.failDiagnostics = true
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)

            assertEquals(false, bridge.lastProvidePaused)
            assertEquals(UrnetworkProvideControlMode.ALWAYS, bridge.lastControlMode)
            assertEquals(UrnetworkProvideNetworkMode.WIFI, bridge.lastNetworkMode)
            assertEquals(0, pipe.closeCalls)
            advanceTimeBy(60_000L)
            runCurrent()

            assertEquals(1, bridge.stopCalls)
            assertEquals(1, pipe.closeCalls)
        }
    }

    @Test
    fun `watchdog diagnostics exception releases each resource despite independent cleanup failures`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        every { monitor.stop() } throws IllegalStateException("monitor unavailable")
        every { locks.release() } throws IllegalStateException("lock unavailable")
        val pipe = RecordingPipe()
        relayTest(networkMonitor = monitor, relayLockManager = locks, pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
            bridge.failDiagnostics = true
            bridge.failStop = true
            advanceTimeBy(59_999L)
            runCurrent()
            assertEquals(0, pipe.closeCalls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, pipe.closeCalls)
            tunnelStateFlow.value = TunnelState.Idle
            advanceTimeBy(120_000L)
            runCurrent()

            verify(exactly = 1) { monitor.stop() }
            verify(exactly = 1) { locks.release() }
            assertEquals(1, bridge.stopCalls)
            assertEquals(1, pipe.closeCalls)
        }
    }

    @Test
    fun `monitor and lock acquisition failures do not prevent shutdown or next connection`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        every { monitor.start(any()) } throws IllegalStateException("registration failed")
        every { locks.acquire() } throws IllegalStateException("lock unavailable")
        val pipe = RecordingPipe()
        relayTest(networkMonitor = monitor, relayLockManager = locks, pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
            tunnelStateFlow.value = TunnelState.Idle
            assertEquals(1, bridge.stopCalls)
            assertEquals(1, pipe.closeCalls)
            verify(exactly = 1) { monitor.stop() }
            verify(exactly = 1) { locks.release() }

            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, 1080)
            verify(exactly = 2) { monitor.start(any()) }
            verify(exactly = 2) { locks.acquire() }
            assertEquals(2, bridge.startCalls)
            assertEquals(2, bridge.attachRelayTunCalls)
        }
    }

    private class FakeJwtBootstrapper : UrnetworkJwtBootstrapper {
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

    private class FakePipeFactory(
        private val writeEnd: AutoCloseable = AutoCloseable {},
    ) : DummyPipeFactory {
        override fun create() = DummyPipeFactory.PipeHandle(42, writeEnd)
    }

    private class RecordingPipe : AutoCloseable {
        var closeCalls = 0
        override fun close() {
            closeCalls++
        }
    }

    private class FakeBridge : UrnetworkSdkBridge {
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
