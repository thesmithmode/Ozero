package ru.ozero.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.components.SharedHomeScreen
import ru.ozero.app.ui.components.isCompactHomeLayout
import ru.ozero.app.ui.components.DockTab
import ru.ozero.app.ui.components.EngineChipsRow
import ru.ozero.app.ui.components.ExitNodeStatus
import ru.ozero.app.ui.components.HomeConnectionStatusModel
import ru.ozero.app.ui.components.HomeDock
import ru.ozero.app.ui.components.HomeIpCard
import ru.ozero.app.ui.components.HomeIpModel
import ru.ozero.app.ui.components.HomePeerValue
import ru.ozero.app.ui.components.HomePowerControl
import ru.ozero.app.ui.components.HomeCardsModel
import ru.ozero.app.ui.components.OzeroBackground
import ru.ozero.app.ui.components.OzeroBackgroundState
import ru.ozero.app.ui.components.HomeTrafficModel
import ru.ozero.app.ui.components.HomeTrafficSample
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.components.proxyEndpointModel
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.app.ui.icons.OzeroIcons
import ru.ozero.commonnet.CountryFlag
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onConnectClick: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSplitTunnel: () -> Unit = {},
    onOpenEngineParams: (EngineId?) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    val stagnant by viewModel.stagnant.collectAsStateWithLifecycle()
    val healthStatus by viewModel.healthStatus.collectAsStateWithLifecycle()
    val trafficMode by viewModel.trafficMode.collectAsStateWithLifecycle()
    val manualEngine by viewModel.manualEngine.collectAsStateWithLifecycle()
    val engineAutoPriority by viewModel.engineAutoPriority.collectAsStateWithLifecycle()
    val selectableEngines = (engineAutoPriority + EngineId.OPERA + EngineId.GFVPN).distinct()
    val speedHistory by viewModel.speedHistory.collectAsStateWithLifecycle()
    val urnetworkPeerCount by viewModel.urnetworkPeerCount.collectAsStateWithLifecycle()
    val urnetworkPeerSearchSeconds by viewModel.urnetworkPeerSearchSeconds.collectAsStateWithLifecycle()
    val ipInfo by viewModel.ipInfo.collectAsStateWithLifecycle()
    val killswitchActive by viewModel.killswitchActive.collectAsStateWithLifecycle()
    val switching by viewModel.switching.collectAsStateWithLifecycle()
    val isReconnecting by viewModel.isReconnecting.collectAsStateWithLifecycle()
    val powerState by viewModel.powerDiscState.collectAsStateWithLifecycle()
    val backgroundState = powerState.toBackgroundState()
    val isConnected = state is TunnelState.Connected
    OzeroBackground(state = backgroundState) {
        ExpertMainContent(
            state = ExpertMainState(
                tunnelState = state,
                switching = switching,
                stats = stats,
                speedHistory = speedHistory,
                stagnant = stagnant,
                healthStatus = healthStatus,
                powerState = powerState,
                isConnected = isConnected,
                manualEngine = manualEngine,
                trafficMode = trafficMode,
                engineAutoPriority = selectableEngines,
                urnetworkPeerCount = urnetworkPeerCount,
                urnetworkPeerSearchSeconds = urnetworkPeerSearchSeconds,
                ipInfo = ipInfo,
                killswitchActive = killswitchActive,
                isReconnecting = isReconnecting,
            ),
            callbacks = ExpertMainCallbacks(
                onConnectClick = onConnectClick,
                onManualEngineSelect = viewModel::onManualEngineSelect,
                onRefreshIpInfo = viewModel::refreshIpInfo,
                onOpenEngineParams = onOpenEngineParams,
                onOpenSplitTunnel = onOpenSplitTunnel,
                onOpenSettings = onOpenSettings,
            ),
        )
    }
}

internal fun isCompactMainLayout(
    width: Dp,
    height: Dp,
    fontScale: Float,
): Boolean =
    isCompactHomeLayout(width, height, fontScale)

private const val URNETWORK_PEER_SEARCH_VISIBLE_THRESHOLD_S: Int = 20

data class ExpertMainState(
    val tunnelState: TunnelState,
    val switching: SwitchingTransition?,
    val stats: TunnelStats?,
    val speedHistory: List<SpeedSample>,
    val stagnant: Boolean,
    val healthStatus: HealthMonitor.Status,
    val powerState: PowerDiscState,
    val isConnected: Boolean,
    val manualEngine: EngineId?,
    val engineAutoPriority: List<EngineId>,
    val urnetworkPeerCount: Int,
    val urnetworkPeerSearchSeconds: Int,
    val ipInfo: IpInfoState,
    val killswitchActive: Boolean,
    val isReconnecting: Boolean = false,
    val trafficMode: TrafficMode = TrafficMode.TUN,
)

data class ExpertMainCallbacks(
    val onConnectClick: () -> Unit,
    val onManualEngineSelect: (EngineId?) -> Unit,
    val onRefreshIpInfo: () -> Unit,
    val onOpenEngineParams: (EngineId?) -> Unit,
    val onOpenSplitTunnel: () -> Unit,
    val onOpenSettings: () -> Unit,
)

@Composable
internal fun ExpertMainContent(
    state: ExpertMainState,
    callbacks: ExpertMainCallbacks,
) {
    val tunnelState = state.tunnelState
    val switching = state.switching
    val stats = state.stats
    val speedHistory = state.speedHistory
    val stagnant = state.stagnant
    val healthStatus = state.healthStatus
    val powerState = state.powerState
    val isConnected = state.isConnected
    val manualEngine = state.manualEngine
    val engineAutoPriority = state.engineAutoPriority
    val urnetworkPeerCount = state.urnetworkPeerCount
    val urnetworkPeerSearchSeconds = state.urnetworkPeerSearchSeconds
    val ipInfo = state.ipInfo
    val killswitchActive = state.killswitchActive
    val isReconnecting = state.isReconnecting
    val onConnectClick = callbacks.onConnectClick
    val onManualEngineSelect = callbacks.onManualEngineSelect
    val onRefreshIpInfo = callbacks.onRefreshIpInfo
    val onOpenEngineParams = callbacks.onOpenEngineParams
    val onOpenSplitTunnel = callbacks.onOpenSplitTunnel
    val onOpenSettings = callbacks.onOpenSettings
    val visualConnected = isConnected ||
        switching != null ||
        tunnelState is TunnelState.Probing ||
        tunnelState is TunnelState.Connecting
    SharedHomeScreen(
        scrollState = rememberScrollState(),
        status = HomeConnectionStatusModel(
            title = stringResource(pickStatusLabelRes(tunnelState, switching, urnetworkPeerCount, isReconnecting)),
            subtitle = pickStatusEngine(tunnelState, switching),
            animationKey = switching to tunnelState,
        ),
        power = HomePowerControl(
            state = powerState,
            onClick = onConnectClick,
            description = stringResource(
                if (isConnected) R.string.a11y_disconnect_button else R.string.a11y_connect_button,
            ),
            logo = painterResource(R.drawable.ozero_logo_white),
        ),
        cards = expertStatusModel(
            visualConnected = visualConnected,
            killswitchActive = killswitchActive,
            manualEngine = manualEngine,
            tunnelState = tunnelState,
            switching = switching,
            trafficMode = state.trafficMode,
            urnetworkPeerCount = urnetworkPeerCount,
            urnetworkPeerSearchSeconds = urnetworkPeerSearchSeconds,
            ipInfo = ipInfo,
            stats = stats,
            speedHistory = speedHistory,
            stagnant = stagnant,
            healthStatus = healthStatus,
            onRefreshIpInfo = onRefreshIpInfo,
        ),
        engineSelector = { _ ->
            EngineChipsRow(
                selectedEngine = resolveUiSelectedEngine(tunnelState, switching, manualEngine),
                engineOrder = engineAutoPriority,
                onSelect = onManualEngineSelect,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        dock = HomeDock(
            tabs = expertDockTabs(),
            activeTabId = DOCK_TAB_HOME,
            onTabSelected = { id ->
                when (id) {
                    DOCK_TAB_SERVERS -> onOpenEngineParams(
                        resolveUiSelectedEngine(tunnelState, switching, manualEngine),
                    )
                    DOCK_TAB_SPLIT_TUNNEL -> onOpenSplitTunnel()
                    DOCK_TAB_SETTINGS -> onOpenSettings()
                }
            },
        ),
    )
}

@Composable
@Suppress("LongParameterList")
private fun expertStatusModel(
    visualConnected: Boolean,
    killswitchActive: Boolean,
    manualEngine: EngineId?,
    tunnelState: TunnelState,
    switching: SwitchingTransition?,
    trafficMode: TrafficMode,
    urnetworkPeerCount: Int,
    urnetworkPeerSearchSeconds: Int,
    ipInfo: IpInfoState,
    stats: TunnelStats?,
    speedHistory: List<SpeedSample>,
    stagnant: Boolean,
    healthStatus: HealthMonitor.Status,
    onRefreshIpInfo: () -> Unit,
): HomeCardsModel {
    val urnetworkActive = isUrnetworkVisibleInMain(tunnelState, switching, manualEngine)
    val clipboard = LocalClipboardManager.current
    return HomeCardsModel(
        killswitchText = if (killswitchActive) stringResource(R.string.killswitch_active_badge) else null,
        stagnationText = if (visualConnected && stagnant) stringResource(R.string.main_stagnation_warning) else null,
        degradedText = if (visualConnected && healthStatus == HealthMonitor.Status.DEGRADED) {
            stringResource(R.string.main_health_degraded)
        } else {
            null
        },
        degradedHint = if (visualConnected && healthStatus == HealthMonitor.Status.DEGRADED) {
            stringResource(R.string.main_health_degraded_hint)
        } else {
            null
        },
        ip = if (visualConnected) {
            ipInfoModel(
                state = ipInfo, onRefresh = onRefreshIpInfo,
                urnetworkPeerCount = if (urnetworkActive) urnetworkPeerCount else null,
                urnetworkSearchSeconds = if (urnetworkActive) urnetworkPeerSearchSeconds else null,
            )
        } else {
            null
        },
        proxy = proxyEndpointModel(trafficMode, tunnelState, switching),
        onCopyProxy = { clipboard.setText(AnnotatedString(it)) },
        traffic = homeTrafficModel(stats, speedHistory),
    )
}

internal fun resolveUiSelectedEngine(
    tunnelState: TunnelState,
    switching: SwitchingTransition?,
    manualEngine: EngineId?,
): EngineId? {
    val phase = tunnelState.homePhase()
    val runtimeEngine = when (tunnelState) {
        is TunnelState.Probing -> tunnelState.engineId
        is TunnelState.Connecting -> tunnelState.engineId
        is TunnelState.Connected -> tunnelState.engineId
        is TunnelState.Failed -> tunnelState.engineId
        else -> null
    }
    return resolveHomeEngine(phase, runtimeEngine, switching?.to, manualEngine)
}

private fun TunnelState.homePhase(): HomeEnginePhase = when (this) {
    TunnelState.Idle -> HomeEnginePhase.Idle
    is TunnelState.Probing -> HomeEnginePhase.Probing
    is TunnelState.Connecting -> HomeEnginePhase.Connecting
    is TunnelState.Connected -> HomeEnginePhase.Connected
    is TunnelState.Failed -> HomeEnginePhase.Failed
    TunnelState.Disconnecting -> HomeEnginePhase.Disconnecting
}

internal fun isUrnetworkVisibleInMain(
    state: TunnelState,
    switching: SwitchingTransition? = null,
    manualEngine: EngineId?,
): Boolean = resolveUiSelectedEngine(state, switching, manualEngine) == EngineId.URNETWORK

@Composable
private fun expertDockTabs(): List<DockTab> {
    val labelHome = stringResource(R.string.tab_main)
    val labelServers = stringResource(R.string.tab_servers)
    val labelSplit = stringResource(R.string.tab_tunneling)
    val labelSettings = stringResource(R.string.tab_settings)
    return remember(labelHome, labelServers, labelSplit, labelSettings) {
        listOf(
            DockTab(DOCK_TAB_HOME, Icons.Filled.Home, labelHome),
            DockTab(DOCK_TAB_SERVERS, Icons.Filled.LocationOn, labelServers),
            DockTab(DOCK_TAB_SPLIT_TUNNEL, OzeroIcons.CallSplit, labelSplit),
            DockTab(DOCK_TAB_SETTINGS, Icons.Filled.Settings, labelSettings),
        )
    }
}

private fun PowerDiscState.toBackgroundState(): OzeroBackgroundState = when (this) {
    PowerDiscState.Connected -> OzeroBackgroundState.Connected
    PowerDiscState.Connecting, PowerDiscState.Switching -> OzeroBackgroundState.Connecting
    PowerDiscState.Off -> OzeroBackgroundState.Off
}

@Composable
internal fun IpInfoCard(
    state: IpInfoState,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    urnetworkPeerCount: Int? = null,
    urnetworkSearchSeconds: Int? = null,
) {
    HomeIpCard(ipInfoModel(state, onRefresh, urnetworkPeerCount, urnetworkSearchSeconds), modifier)
}

@Composable
private fun ipInfoModel(
    state: IpInfoState,
    onRefresh: () -> Unit,
    urnetworkPeerCount: Int?,
    urnetworkSearchSeconds: Int?,
): HomeIpModel {
    val showPeerColumn = urnetworkPeerCount != null || urnetworkSearchSeconds != null
    val status = when (state) {
        IpInfoState.Idle, IpInfoState.Loading -> ExitNodeStatus.Loading
        IpInfoState.AutoSelected -> ExitNodeStatus.TextValue(stringResource(R.string.urnetwork_auto_select))
        is IpInfoState.Loaded -> ExitNodeStatus.Value(
            ip = state.info.ip, country = state.info.country, city = state.info.city,
            flag = if (state.info.countryCode?.length == 2) CountryFlag.emoji(state.info.countryCode) else null,
        )
        is IpInfoState.Error -> ExitNodeStatus.Error(stringResource(R.string.ip_card_error, state.message))
    }
    val peer = if (showPeerColumn) {
        val (label, tag) = when {
            urnetworkPeerCount != null && urnetworkPeerCount > 0 ->
                urnetworkPeerCount.toString() to MainScreenTestTags.URNETWORK_PEER_COUNT
            urnetworkSearchSeconds != null && urnetworkSearchSeconds >= URNETWORK_PEER_SEARCH_VISIBLE_THRESHOLD_S ->
                stringResource(R.string.engine_status_peers_searching_value, urnetworkSearchSeconds) to
                    MainScreenTestTags.URNETWORK_PEER_SEARCHING
            else -> stringResource(R.string.engine_status_peers_unavailable) to MainScreenTestTags.URNETWORK_PEER_COUNT
        }
        HomePeerValue(stringResource(R.string.engine_status_peers_title), label, tag)
    } else {
        null
    }
    return HomeIpModel(
        title = stringResource(R.string.ip_card_title), status = status,
        loadingText = stringResource(R.string.ip_card_loading), refreshText = stringResource(R.string.ip_card_refresh),
        unknownText = stringResource(R.string.ip_card_country_unknown), peer = peer,
        onRefresh = onRefresh, tagged = true,
    )
}

@Composable
private fun homeTrafficModel(
    stats: TunnelStats?,
    speedHistory: List<SpeedSample>,
): HomeTrafficModel {
    val context = LocalContext.current
    return HomeTrafficModel(
        samples = speedHistory.map { HomeTrafficSample(it.tsMs, it.rxBps, it.txBps) },
        sessionStartMs = stats?.sessionStartMs ?: 0L,
        rxBps = stats?.bpsIn ?: 0.0, txBps = stats?.bpsOut ?: 0.0,
        rxBytes = stats?.rxBytes ?: 0L, txBytes = stats?.txBytes ?: 0L,
        totalsAvailable = true, speedAvailable = true,
        labels = mapOf(
            TrafficTimeframe.M1 to stringResource(R.string.chart_tf_1min),
            TrafficTimeframe.M5 to stringResource(R.string.chart_tf_5min),
            TrafficTimeframe.M30 to stringResource(R.string.chart_tf_30min),
            TrafficTimeframe.H1 to stringResource(R.string.chart_tf_1h),
        ),
        formatSpeed = BytesFormatter::humanReadablePerSec,
        formatTotal = BytesFormatter::humanReadable,
        formatUptime = { context.getString(R.string.stats_uptime, BytesFormatter.durationHms(it)) },
    )
}

internal fun pickStatusLabelRes(
    state: TunnelState,
    switching: SwitchingTransition?,
    urnetworkPeerCount: Int,
    isReconnecting: Boolean,
): Int {
    if (switching != null) return R.string.main_status_switching
    if (state is TunnelState.Connected &&
        state.engineId == EngineId.URNETWORK &&
        urnetworkPeerCount == 0
    ) {
        return R.string.main_status_urnetwork_searching
    }
    return when (state) {
        is TunnelState.Idle -> R.string.main_status_disconnected
        is TunnelState.Probing -> probingLabelRes(state.engineId, isReconnecting)
        is TunnelState.Connecting ->
            if (isReconnecting) R.string.main_status_reconnecting else R.string.main_status_connecting
        is TunnelState.Connected -> R.string.main_status_connected
        is TunnelState.Failed ->
            if (isReconnecting) R.string.main_status_reconnecting else R.string.main_status_failed
        is TunnelState.Disconnecting -> R.string.main_status_disconnecting
    }
}

internal fun probingLabelRes(engineId: EngineId?, isReconnecting: Boolean): Int {
    if (isReconnecting) return R.string.main_status_reconnecting
    if (engineId == null) return R.string.main_status_probing
    return when (engineId) {
        EngineId.WARP -> R.string.main_status_probing_warp
        EngineId.MASQUE -> R.string.main_status_connecting
        EngineId.BYEDPI -> R.string.main_status_connecting
        EngineId.URNETWORK -> R.string.main_status_probing
        EngineId.FPTN -> R.string.main_status_probing
        EngineId.SINGBOX -> R.string.main_status_connecting
        EngineId.OPERA -> R.string.main_status_connecting
        EngineId.GFVPN -> R.string.main_status_connecting
    }
}

private fun pickStatusEngine(state: TunnelState, switching: SwitchingTransition?): String? {
    val engine = when (state) {
        is TunnelState.Connecting -> state.engineId.name
        is TunnelState.Connected -> state.engineId.name
        is TunnelState.Failed -> state.engineId.name
        else -> null
    }
    return resolveHomeStatusEngine(state.homePhase(), engine, switching != null, switching?.from?.name)
}

private const val DOCK_TAB_HOME = "home"
private const val DOCK_TAB_SERVERS = "servers"
private const val DOCK_TAB_SPLIT_TUNNEL = "split_tunnel"
private const val DOCK_TAB_SETTINGS = "settings"
