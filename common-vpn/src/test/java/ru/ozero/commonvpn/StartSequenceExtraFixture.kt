package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.settings.SettingsModel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

abstract class StartSequenceExtraFixture {
    protected fun startFixture(
        vararg engines: EnginePlugin,
        settings: SettingsModel,
        settingsFlow: Flow<SettingsModel>? = null,
        stopping: Boolean = false,
        splitTunnelRulesProvider: SplitTunnelRulesProvider = SplitTunnelRulesProvider.NoOp,
        sessionStatsRecorder: SessionStatsRecorder = RecordingSessionStatsRecorder(),
        failureHandled: Boolean = false,
    ): StartFixture {
        val tunnelController = TunnelController()
        val healthMonitor = mockk<HealthMonitor>(relaxed = true)
        val statsLogger = mockk<TunnelStatsLogger>(relaxed = true)
        val engineWatchdog = mockk<EngineWatchdogCoordinator>(relaxed = true)
        val tunnelGateway = mockk<HevTunnelGateway>(relaxed = true)
        val tunBuilderHelper = mockk<TunBuilderHelper>(relaxed = true)
        val stopRequested = AtomicBoolean(false)
        val killswitchValues = mutableListOf<Boolean>()
        val settingsRepository = StaticSettingsRepository(settingsFlow ?: flowOf(settings))
        coEvery { healthMonitor.start(any()) } returns Unit
        every { statsLogger.start() } returns Unit
        every { engineWatchdog.startHealthKillswitchWatcher(any()) } returns Unit
        every { engineWatchdog.startStagnationWatchdog(any()) } returns Unit
        every { engineWatchdog.startPeerWatchdog(any()) } returns Unit
        every { engineWatchdog.handleEngineFailure(any(), any()) } answers {
            if (!failureHandled) {
                tunnelController.onEngineDied(firstArg(), secondArg())
                stopRequested.set(true)
            }
            failureHandled
        }
        val collaborators = StartSequenceCollaborators(
            enginePlugins = engines.toSet(),
            chainOrchestrator = ChainOrchestrator(engines.toSet()),
            tunnelController = tunnelController,
            tunnelGateway = tunnelGateway,
            healthMonitor = healthMonitor,
            tunBuilderHelper = tunBuilderHelper,
            engineWatchdog = engineWatchdog,
            statsLogger = statsLogger,
            splitTunnelRulesProvider = splitTunnelRulesProvider,
            settingsRepository = settingsRepository,
            sessionStatsRecorder = sessionStatsRecorder,
        )
        val state = StartSequenceState(
            tunFdRef = AtomicReference<android.os.ParcelFileDescriptor?>(null),
            tunIfaceNameRef = AtomicReference<String?>(null),
            lockdownStartupFdRef = AtomicReference<android.os.ParcelFileDescriptor?>(null),
            sessionStartMsRef = AtomicReference(0L),
            sessionIdRef = AtomicReference(-1L),
            stopping = AtomicBoolean(stopping),
        )
        val coordinator = StartSequenceCoordinator(
            packageName = "ru.ozero.test",
            deps = collaborators,
            state = state,
            killswitchSetter = { killswitchValues += it },
            stopVpnRequest = { stopRequested.set(true) },
        )
        return StartFixture(
            coordinator = coordinator,
            state = state,
            killswitchValues = killswitchValues,
            settingsRepository = settingsRepository,
            stopRequested = stopRequested,
            tunnelController = tunnelController,
            tunnelGateway = tunnelGateway,
            tunBuilderHelper = tunBuilderHelper,
            engineWatchdog = engineWatchdog,
            statsLogger = statsLogger,
            healthMonitor = healthMonitor,
        )
    }

    protected data class StartFixture(
        val coordinator: StartSequenceCoordinator,
        val state: StartSequenceState,
        val killswitchValues: List<Boolean>,
        val tunnelController: TunnelController,
        val tunnelGateway: HevTunnelGateway,
        val tunBuilderHelper: TunBuilderHelper,
        val engineWatchdog: EngineWatchdogCoordinator,
        val statsLogger: TunnelStatsLogger,
        val healthMonitor: HealthMonitor,
        val settingsRepository: StaticSettingsRepository,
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

    protected class FailingSplitTunnelRulesProvider : SplitTunnelRulesProvider {
        var allowlistReads = 0
            private set
        var blocklistReads = 0
            private set

        override suspend fun allowlistPackages(): Set<String> {
            allowlistReads++
            error("allowlist unavailable")
        }

        override suspend fun blocklistPackages(): Set<String> {
            blocklistReads++
            error("blocklist unavailable")
        }
    }

    protected class FakeEnginePlugin(
        override val id: EngineId,
        private val socksPort: Int = 2080,
        override val capabilities: EngineCapabilities,
        private val startResult: StartResult = StartResult.Success(socksPort),
        private val readyResult: EnginePlugin.ReadyResult = EnginePlugin.ReadyResult.Ready,
        private val preflightResult: EnginePreflight.Result? = null,
        private val preflightThrows: Boolean = false,
        private val preflightDelayMs: Long = 0L,
        private val startThrows: Boolean = false,
    ) : EnginePlugin {
        val startedConfigs = mutableListOf<EngineConfig>()
        var stopCalls = 0

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            startedConfigs += config
            if (startThrows) error("chain start down")
            return startResult
        }

        override suspend fun stop() {
            stopCalls++
        }

        override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
        override fun stats(): Flow<EngineStats> = flowOf(EngineStats(activeConnections = 0))
        override suspend fun awaitReady(): EnginePlugin.ReadyResult = readyResult
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig? = engineConfig()
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig? = engineConfig()
        override fun preflight(): EnginePreflight? = preflightResult?.let { result ->
            EnginePreflight { _ ->
                if (preflightDelayMs > 0L) delay(preflightDelayMs)
                if (preflightThrows) error("preflight down")
                result
            }
        } ?: if (preflightThrows) {
            EnginePreflight { _ -> error("preflight down") }
        } else if (preflightDelayMs > 0L) {
            EnginePreflight { _ ->
                delay(preflightDelayMs)
                EnginePreflight.Result.Ok
            }
        } else {
            null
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

    protected class FakeTunEnginePlugin(
        override val id: EngineId,
        private val attachResult: TunAttachResult,
        private val startResult: StartResult = StartResult.Success(0),
        private val tunSpec: TunSpec? = TunSpec(
            sessionName = "warp",
            mtu = 1280,
            blocking = true,
            ipv4Address = "10.0.0.2",
            ipv4PrefixLength = 32,
            dnsServers = listOf("1.1.1.1"),
        ),
        private val attachThrows: Boolean = false,
        private val onAttach: () -> Unit = {},
    ) : EnginePlugin, TunFdAcceptor {
        override val capabilities = EngineCapabilities(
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
        var stopCalls = 0
        val attachCalls: Int
            get() = attachedFds.size

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            startedConfigs += config
            return startResult
        }

        override suspend fun stop() {
            stopCalls++
        }

        override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
        override fun stats(): Flow<EngineStats> = flowOf(EngineStats(activeConnections = 0))
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig =
            EngineConfig.WarpProxy(socksPort = 0)

        override suspend fun tunSpec(): TunSpec? = tunSpec

        override suspend fun attachTun(tunFd: Int): TunAttachResult {
            attachedFds += tunFd
            onAttach()
            if (attachThrows) error("attach down")
            return attachResult
        }
    }

    protected fun mockTunFd(rawFd: Int, dupFd: Int, closeThrows: Boolean = false): ParcelFileDescriptor {
        val duplicate = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { detachFd() } returns dupFd
        }
        return mockk(relaxed = true) {
            every { fd } returns rawFd
            every { dup() } returns duplicate
            if (closeThrows) {
                every { close() } throws IllegalStateException("close failed")
            }
        }
    }

    protected fun mockTunBuilder(fd: ParcelFileDescriptor?): VpnService.Builder {
        val builder = mockk<VpnService.Builder>(relaxed = true)
        every { builder.addRoute(any<String>(), any()) } returns builder
        every { builder.addDisallowedApplication(any()) } returns builder
        every { builder.addAllowedApplication(any()) } returns builder
        every { builder.establish() } returns fd
        return builder
    }

    protected class StaticSettingsRepository(
        flow: Flow<SettingsModel>,
    ) : StartSequenceReadOnlySettingsRepository() {
        private val backing = flow
        var reads = 0

        override val settings: Flow<SettingsModel>
            get() {
                reads++
                return backing
            }
    }

    protected class RecordingSessionStatsRecorder : SessionStatsRecorder {
        val startedEngines = mutableListOf<String>()

        override suspend fun startSession(engineId: String, startedAt: Long): Long {
            startedEngines += engineId
            return startedEngines.size.toLong()
        }

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) = Unit
    }

    protected class FailingSessionStatsRecorder : SessionStatsRecorder {
        override suspend fun startSession(engineId: String, startedAt: Long): Long =
            error("session store down")

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) = Unit
    }
}
