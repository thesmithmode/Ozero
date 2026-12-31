package ru.ozero.app

import com.bringyour.sdk.LocationsViewController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.app.ui.MainViewModel
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonnet.IpInfoProvider
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.IpProbeRoute
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType

@OptIn(ExperimentalCoroutinesApi::class)
abstract class MainViewModelFixture {
    private val dispatcher = StandardTestDispatcher()
    protected lateinit var tunnelController: TunnelController
    private lateinit var healthMonitor: HealthMonitor
    protected lateinit var settingsRepository: FakeSettingsRepository
    protected lateinit var ipInfoProvider: FakeIpInfoProvider
    protected lateinit var byedpiPlugin: FakeEnginePlugin
    protected lateinit var warpPlugin: FakeEnginePlugin
    protected lateinit var urnetworkPlugin: FakeEnginePlugin
    private lateinit var urnetworkBridge: FakeUrnetworkBridge
    protected lateinit var viewModel: MainViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        tunnelController = TunnelController()
        healthMonitor = HealthMonitor()
        settingsRepository = FakeSettingsRepository()
        ipInfoProvider = FakeIpInfoProvider()
        byedpiPlugin = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            route = { IpProbeRoute.Default },
            strategy = { ExitNodeStrategy.DirectHttp },
        )
        warpPlugin = FakeEnginePlugin(EngineId.WARP, route = {
            IpProbeRoute.StaticLocation(country = "Cloudflare WARP", countryCode = null)
        })
        urnetworkPlugin = FakeEnginePlugin(EngineId.URNETWORK, route = {
            IpProbeRoute.Unavailable("URnetwork location pending")
        })
        urnetworkBridge = FakeUrnetworkBridge()
        viewModel = MainViewModel(
            tunnelController,
            healthMonitor,
            settingsRepository,
            urnetworkBridge,
            ipInfoProvider,
            setOf(byedpiPlugin, warpPlugin, urnetworkPlugin),
        )
    }

    protected fun newViewModel(
        bridge: UrnetworkSdkBridge = urnetworkBridge,
        plugins: Set<EnginePlugin> = setOf(byedpiPlugin, warpPlugin, urnetworkPlugin),
        repository: SettingsRepository = settingsRepository,
    ): MainViewModel = MainViewModel(
        tunnelController,
        healthMonitor,
        repository,
        bridge,
        ipInfoProvider,
        plugins,
    )

    protected class FakeEnginePlugin(
        override val id: EngineId,
        private val route: (Int) -> IpProbeRoute,
        private val strategy: ((Int) -> ExitNodeStrategy)? = null,
        private val statsFlow: Flow<EngineStats> = emptyFlow(),
    ) : EnginePlugin {
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = false,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
        )
        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult =
            StartResult.Failure("test fake")
        override suspend fun stop() = Unit
        override suspend fun probe(): ProbeResult = ProbeResult.Failure("test fake")
        override fun stats(): Flow<EngineStats> = statsFlow
        override suspend fun ipProbeRoute(socksPort: Int): IpProbeRoute = route(socksPort)
        override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy =
            strategy?.invoke(socksPort) ?: when (val r = route(socksPort)) {
                IpProbeRoute.Default -> ExitNodeStrategy.DirectHttp
                IpProbeRoute.AutoSelected -> ExitNodeStrategy.AutoSelected()
                is IpProbeRoute.Socks -> ExitNodeStrategy.ViaSocks(r.host, r.port)
                is IpProbeRoute.StaticLocation -> ExitNodeStrategy.LocationOnly(r.country, r.countryCode)
                is IpProbeRoute.Unavailable -> ExitNodeStrategy.Unavailable(r.reason)
            }
    }

    protected class FakeIpInfoProvider(
        @Volatile var result: Result<IpInfo> = Result.success(
            IpInfo(
                ip = "203.0.113.1",
                country = "Germany",
                countryCode = "DE",
                city = "Berlin",
                fetchedAtMs = 1_700_000_000_000L,
            ),
        ),
    ) : IpInfoProvider {
        var fetchHandler: (suspend () -> Result<IpInfo>)? = null

        @Volatile var calls: Int = 0

        @Volatile var fetchCalls: Int = 0

        @Volatile var fetchViaCalls: Int = 0

        @Volatile var lastSocksHost: String? = null

        @Volatile var lastSocksPort: Int? = null

        @Volatile var lastSocketFactoryUsed: Boolean = false

        override suspend fun fetch(): Result<IpInfo> {
            calls += 1
            fetchCalls += 1
            return fetchHandler?.invoke() ?: result
        }
        override suspend fun fetchVia(socksHost: String?, socksPort: Int?): Result<IpInfo> {
            calls += 1
            fetchViaCalls += 1
            lastSocksHost = socksHost
            lastSocksPort = socksPort
            return result
        }
        override suspend fun fetchViaSocketFactory(
            socketFactory: javax.net.SocketFactory?,
        ): Result<IpInfo> {
            calls += 1
            lastSocketFactoryUsed = socketFactory != null
            return result
        }
    }

    protected class FakeUrnetworkBridge(var peers: Int = 0, var running: Boolean = true) : UrnetworkSdkBridge {
        var applyCalls: Int = 0
        var lastWindowType: UrnetworkWindowType? = null
        var lastFixedIp: Boolean? = null
        var lastAllowDirect: Boolean? = null

        override suspend fun start(
            walletAddress: String,
            apiUrl: String,
            connectUrl: String,
            byClientJwt: String,
        ): UrnetworkSdkBridge.StartResult = UrnetworkSdkBridge.StartResult.Success
        override suspend fun stop() = Unit
        override fun isRunning(): Boolean = running
        override suspend fun attachTun(tunFd: Int): UrnetworkSdkBridge.AttachResult =
            UrnetworkSdkBridge.AttachResult.Success
        override fun connectTo(location: UrnetworkSdkBridge.LocationToken) = Unit
        override fun connectBestAvailable() = Unit
        override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? = null
        override fun openLocationsViewController(): LocationsViewController? = null
        override fun setProvidePaused(paused: Boolean) = Unit
        override fun isProvidePaused(): Boolean = true
        override fun peerCount(): Int = peers
        override fun unpaidByteCount(): Long = 0L
        override fun fetchTransferStats() = Unit
        override suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot? = null
        override fun applyPerformanceProfile(
            windowType: UrnetworkWindowType,
            fixedIpSize: Boolean,
            allowDirect: Boolean,
        ) {
            applyCalls += 1
            lastWindowType = windowType
            lastFixedIp = fixedIpSize
            lastAllowDirect = allowDirect
        }
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected class FakeSettingsRepository : SettingsRepository {
        private val state = MutableStateFlow(SettingsModel.DEFAULT)
        override val settings: Flow<SettingsModel> = state.asStateFlow()

        val manualEngineUpdates = mutableListOf<EngineId?>()

        fun emit(model: SettingsModel) {
            state.value = model
        }

        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setManualEngine(engine: EngineId?) {
            manualEngineUpdates += engine
        }
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
    }
}
