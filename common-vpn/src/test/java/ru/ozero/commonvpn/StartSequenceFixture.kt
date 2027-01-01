package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

abstract class StartSequenceFixture {
    protected fun StartFixture.failureRouter(
        scope: kotlinx.coroutines.CoroutineScope,
        chain: ChainOrchestrator,
    ): RuntimeFailureRouter {
        val watchdog = EngineWatchdogCoordinator(
            scope = scope,
            healthMonitor = healthMonitor,
            enginePlugins = emptySet(),
            tunnelController = tunnelController,
            chainOrchestrator = chain,
            tunnelGateway = tunnelGateway,
            notificationFactory = mockk(relaxed = true),
            tunFdRef = state.tunFdRef,
            lockdownStartupFdRef = state.lockdownStartupFdRef,
            statsJobRef = AtomicReference(null),
            stopping = state.stopping,
            starting = AtomicBoolean(false),
            killswitchProvider = { killswitchValues.last() },
            stopVpnRequest = { stopRequested.set(true) },
            retryConfirmedFailure = { id ->
                val retry = coordinator.claimConfirmedFailure(id)
                if (retry != null) scope.launch { retry() }
                retry != null
            },
        )
        every { engineWatchdog.handleEngineFailure(any(), any()) } answers {
            watchdog.handleEngineFailure(firstArg(), secondArg())
        }
        return RuntimeFailureRouter().apply { bind { id, reason -> watchdog.handleEngineFailure(id, reason) } }
    }

    protected fun customTunBuilder(original: ParcelFileDescriptor): VpnService.Builder = mockk {
        every { addRoute("0.0.0.0", 0) } returns this@mockk
        every { addDisallowedApplication("ru.ozero.test") } returns this@mockk
        every { establish() } returns original
    }

    protected fun explicitPairFixture(mode: TrafficMode, result: ProbeResult): Pair<StartFixture, FakeEnginePlugin> {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 3101, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(
            EngineId.SINGBOX,
            3102,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        second.probeResult = result
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = mode,
                manualEngine = EngineId.SINGBOX,
                singboxUseByeDpiUpstream = true,
            ),
        )
        if (mode == TrafficMode.TUN) {
            fixture.establishedTunFd()
            every { fixture.tunnelGateway.start(any()) } returns 0
        }
        return fixture to second
    }

    protected fun startFixture(
        vararg engines: EnginePlugin,
        settings: SettingsModel,
        settingsFlow: Flow<SettingsModel>? = null,
        stopping: Boolean = false,
        splitTunnelRulesProvider: SplitTunnelRulesProvider = SplitTunnelRulesProvider.NoOp,
        chainOrchestrator: ChainOrchestrator = ChainOrchestrator(engines.toSet()),
        history: EngineAttemptHistory? = null,
        network: () -> Any? = { null },
        configRevision: () -> Long = { 0L },
        vpnPermissionGranted: () -> Boolean = { true },
        sessionRecorderOverride: SessionStatsRecorder? = null,
        accountingWrites: SessionEndWriteQueue = SessionEndWrites.queue,
    ): StartFixture {
        val tunnelController = TunnelController()
        val healthMonitor = mockk<HealthMonitor>(relaxed = true)
        val statsLogger = mockk<TunnelStatsLogger>(relaxed = true)
        val engineWatchdog = mockk<EngineWatchdogCoordinator>(relaxed = true)
        val tunnelGateway = mockk<HevTunnelGateway>(relaxed = true)
        val tunBuilderHelper = mockk<TunBuilderHelper>(relaxed = true)
        val sessionRecorder = RecordingSessionStatsRecorder()
        val stopRequested = AtomicBoolean(false)
        val killswitchValues = mutableListOf<Boolean>()
        val settingsRepository = StaticSettingsRepository(settingsFlow ?: flowOf(settings))
        coEvery { healthMonitor.start(any()) } returns Unit
        every { statsLogger.start() } returns Unit
        every { engineWatchdog.startHealthKillswitchWatcher(any()) } returns Unit
        every { engineWatchdog.startStagnationWatchdog(any()) } returns Unit
        every { engineWatchdog.startPeerWatchdog(any()) } returns Unit
        every { engineWatchdog.handleEngineFailure(any(), any()) } answers {
            tunnelController.onEngineDied(firstArg(), secondArg())
            stopRequested.set(true)
            false
        }
        val collaborators = StartSequenceCollaborators(
            enginePlugins = engines.toSet(),
            chainOrchestrator = chainOrchestrator,
            tunnelController = tunnelController,
            tunnelGateway = tunnelGateway,
            healthMonitor = healthMonitor,
            tunBuilderHelper = tunBuilderHelper,
            engineWatchdog = engineWatchdog,
            statsLogger = statsLogger,
            splitTunnelRulesProvider = splitTunnelRulesProvider,
            settingsRepository = settingsRepository,
            sessionStatsRecorder = sessionRecorderOverride ?: sessionRecorder,
        )
        val state = startState(stopping, accountingWrites)
        val coordinator = StartSequenceCoordinator(
            packageName = "ru.ozero.test",
            deps = collaborators,
            state = state,
            killswitchSetter = { killswitchValues += it },
            stopVpnRequest = { stopRequested.set(true) },
            attemptHistory = history,
            physicalNetwork = network,
            configRevision = configRevision,
            vpnPermissionGranted = vpnPermissionGranted,
        )
        return StartFixture(
            coordinator = coordinator,
            state = state,
            tunnelController = tunnelController,
            tunnelGateway = tunnelGateway,
            healthMonitor = healthMonitor,
            tunBuilderHelper = tunBuilderHelper,
            statsLogger = statsLogger,
            engineWatchdog = engineWatchdog,
            sessionRecorder = sessionRecorder,
            settingsRepository = settingsRepository,
            killswitchValues = killswitchValues,
            stopRequested = stopRequested,
        )
    }

    private fun startState(stopping: Boolean, accountingWrites: SessionEndWriteQueue): StartSequenceState {
        val wallStart = AtomicReference(0L)
        val sessionId = AtomicReference(-1L)
        val elapsedAnchor = AtomicReference<SessionElapsedAnchor?>(null)
        return StartSequenceState(
            tunFdRef = AtomicReference(null),
            tunIfaceNameRef = AtomicReference(null),
            lockdownStartupFdRef = AtomicReference(null),
            sessionStartMsRef = wallStart,
            sessionIdRef = sessionId,
            stopping = AtomicBoolean(stopping),
            elapsedAnchorRef = elapsedAnchor,
            sessionStartAccounting = SessionStartAccounting(sessionId, wallStart, elapsedAnchor, accountingWrites),
        )
    }

    protected fun standaloneProxyCapabilities(
        providesLocalSocksWithoutUpstream: Boolean = true,
    ): EngineCapabilities = EngineCapabilities(
        supportsTcp = true,
        supportsUdp = true,
        supportsDoH = false,
        localOnly = true,
        requiresServer = false,
        supportsUpstreamSocks = false,
        providesLocalSocks = true,
        providesLocalSocksWithoutUpstream = providesLocalSocksWithoutUpstream,
    )

    protected fun tunnelCapabilities(): EngineCapabilities = EngineCapabilities(
        supportsTcp = true,
        supportsUdp = true,
        supportsDoH = false,
        localOnly = true,
        requiresServer = false,
        supportsUpstreamSocks = false,
        providesLocalSocks = true,
        providesLocalSocksWithoutUpstream = false,
    )

    protected data class StartFixture(
        val coordinator: StartSequenceCoordinator,
        val state: StartSequenceState,
        val tunnelController: TunnelController,
        val tunnelGateway: HevTunnelGateway,
        val healthMonitor: HealthMonitor,
        val tunBuilderHelper: TunBuilderHelper,
        val statsLogger: TunnelStatsLogger,
        val engineWatchdog: EngineWatchdogCoordinator,
        val sessionRecorder: RecordingSessionStatsRecorder,
        val settingsRepository: StaticSettingsRepository,
        val killswitchValues: List<Boolean>,
        val stopRequested: AtomicBoolean,
    ) {
        fun establishedTunFd(fd: ParcelFileDescriptor? = testFd()) =
            fd.also { tunFd ->
                val builder = mockk<VpnService.Builder> {
                    every { establish() } returns tunFd
                }
                every { tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
                every { tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder
            }

        private fun testFd(): ParcelFileDescriptor = mockk(relaxed = true) {
            every { fd } returns 42
        }
    }

    protected class FakeEnginePlugin(
        override val id: EngineId,
        private val socksPort: Int = 2080,
        override val capabilities: EngineCapabilities,
        private val startResult: StartResult = StartResult.Success(socksPort),
        private val readyResult: EnginePlugin.ReadyResult = EnginePlugin.ReadyResult.Ready,
        private val preflightResult: EnginePreflight.Result? = null,
        private val onStart: suspend () -> Unit = {},
        private val onStop: () -> Unit = {},
    ) : EnginePlugin {
        val startedConfigs = mutableListOf<EngineConfig>()
        val startedUpstreams = mutableListOf<Upstream>()
        var stopCalls = 0
        var configBuilds = 0
        var preflightCalls = 0
        var probeCalls = 0
        var probeResult: ProbeResult = ProbeResult.Success(1L)
        var probeException: Exception? = null

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            onStart()
            startedUpstreams += upstream
            startedConfigs += config
            return startResult
        }

        override suspend fun stop() {
            onStop()
            stopCalls++
        }

        override suspend fun probe(): ProbeResult {
            probeCalls++
            probeException?.let { throw it }
            return probeResult
        }

        override fun stats(): Flow<EngineStats> = emptyFlow()
        override suspend fun awaitReady(): EnginePlugin.ReadyResult = readyResult
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig? = engineConfig()
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig? {
            configBuilds++
            return engineConfig()
        }

        override fun preflight(): EnginePreflight? {
            preflightCalls++
            return preflightResult?.let { result ->
                EnginePreflight { _ -> result }
            }
        }

        private fun engineConfig(): EngineConfig = when (id) {
            EngineId.BYEDPI -> EngineConfig.ByeDpi(socksPort = socksPort)
            EngineId.WARP -> EngineConfig.WarpProxy(socksPort = socksPort)
            EngineId.URNETWORK -> EngineConfig.Urnetwork(jwtToken = "test", socksPort = socksPort)
            EngineId.SINGBOX -> EngineConfig.Singbox(
                beanBlob = byteArrayOf(1),
                protocolType = 1,
                proxyMode = true,
            )
            EngineId.FPTN -> EngineConfig.Fptn(token = "test")
            EngineId.OPERA -> EngineConfig.Opera(proxyMode = true)
            EngineId.MASQUE -> EngineConfig.Masque(profileJson = "{}", transport = "AUTO")
            EngineId.GFVPN -> EngineConfig.GfVpn
        }
    }

    protected class ThrowingTunEngine(
        override val id: EngineId,
        private val socksPort: Int,
    ) : EnginePlugin, TunFdAcceptor {
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
            providesLocalSocks = true,
            providesLocalSocksWithoutUpstream = false,
        )
        val startedConfigs = mutableListOf<EngineConfig>()
        var stopCalls = 0

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            startedConfigs += config
            return StartResult.Success(socksPort)
        }

        override suspend fun stop() {
            stopCalls++
        }

        override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
        override fun stats(): Flow<EngineStats> = emptyFlow()
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig =
            EngineConfig.ByeDpi(socksPort = socksPort)
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig =
            EngineConfig.ByeDpi(socksPort = socksPort)
        override suspend fun tunSpec(): TunSpec = TunSpec(
            sessionName = "ThrowingTunEngine",
            mtu = 1500,
            blocking = true,
            ipv4Address = "10.0.0.2",
            ipv4PrefixLength = 32,
            dnsServers = listOf("1.1.1.1"),
        )
        override suspend fun attachTun(fd: Int): TunAttachResult = throw IllegalStateException("aidl dead")
    }

    protected class CustomTunEngine(
        override val id: EngineId,
        private val socksPort: Int,
        private val tunSpec: TunSpec? = defaultTunSpec(),
        private val onAttach: () -> TunAttachResult = { TunAttachResult.Success },
    ) : EnginePlugin, TunFdAcceptor {
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
            providesLocalSocks = true,
            providesLocalSocksWithoutUpstream = false,
        )
        val startedConfigs = mutableListOf<EngineConfig>()
        val attachedFds = mutableListOf<Int>()

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            startedConfigs += config
            return StartResult.Success(socksPort)
        }

        override suspend fun stop() = Unit
        override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
        override fun stats(): Flow<EngineStats> = emptyFlow()
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig = engineConfig()
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig = engineConfig()
        override suspend fun tunSpec(): TunSpec? = tunSpec

        override suspend fun attachTun(fd: Int): TunAttachResult {
            attachedFds += fd
            return onAttach()
        }

        private fun engineConfig(): EngineConfig = when (id) {
            EngineId.WARP -> EngineConfig.WarpProxy(socksPort = socksPort)
            EngineId.SINGBOX -> EngineConfig.Singbox(beanBlob = byteArrayOf(1), protocolType = 1, proxyMode = false)
            EngineId.OPERA -> EngineConfig.Opera()
            else -> EngineConfig.ByeDpi(socksPort = socksPort)
        }

        private companion object {
            fun defaultTunSpec(): TunSpec = TunSpec(
                sessionName = "CustomTunEngine",
                mtu = 1500,
                blocking = true,
                ipv4Address = "10.0.0.2",
                ipv4PrefixLength = 32,
                dnsServers = listOf("1.1.1.1"),
            )
        }
    }

    protected class StaticSettingsRepository(
        flow: Flow<SettingsModel>,
    ) : StartSequenceReadOnlySettingsRepository() {
        private val backing = flow
        var reads = 0
        var confirmations = 0

        override suspend fun confirmEngineSelection() {
            confirmations++
        }

        override val settings: Flow<SettingsModel>
            get() {
                reads++
                return backing
            }
    }

    protected class StaticSplitTunnelRulesProvider(
        private val allowlist: Set<String>,
        private val blocklist: Set<String>,
    ) : SplitTunnelRulesProvider {
        var allowlistReads = 0
            private set
        var blocklistReads = 0
            private set

        override suspend fun allowlistPackages(): Set<String> {
            allowlistReads++
            return allowlist
        }

        override suspend fun blocklistPackages(): Set<String> {
            blocklistReads++
            return blocklist
        }
    }

    protected class DelayedSplitTunnelRulesProvider(
        private val allowlist: Set<String> = emptySet(),
        private val blocklist: Set<String> = emptySet(),
    ) : SplitTunnelRulesProvider {
        var allowlistReads = 0
            private set
        var blocklistReads = 0
            private set

        override suspend fun allowlistPackages(): Set<String> {
            allowlistReads++
            delay(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS + 1)
            return allowlist
        }

        override suspend fun blocklistPackages(): Set<String> {
            blocklistReads++
            delay(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS + 1)
            return blocklist
        }
    }

    protected data class SessionEnd(val id: Long, val rx: Long, val tx: Long, val status: SessionStatsRecorder.Status)

    protected class RecordingSessionStatsRecorder : SessionStatsRecorder {
        val startedEngines = mutableListOf<String>()
        val ends = mutableListOf<SessionEnd>()
        var beforeEnd: suspend () -> Unit = {}
        var refuseNextStart = false

        override suspend fun startSession(engineId: String, startedAt: Long): Long {
            startedEngines += engineId
            if (refuseNextStart) {
                refuseNextStart = false
                return -1L
            }
            return startedEngines.size.toLong()
        }

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) {
            beforeEnd()
            ends += SessionEnd(id, rxBytes, txBytes, status)
        }
    }
}
