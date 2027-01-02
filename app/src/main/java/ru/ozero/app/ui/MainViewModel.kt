package ru.ozero.app.ui

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonnet.IpInfoProvider
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import java.io.IOException
import javax.inject.Inject

sealed class IpInfoState {
    data object Idle : IpInfoState()
    data object Loading : IpInfoState()
    data object AutoSelected : IpInfoState()
    data class Loaded(val info: IpInfo) : IpInfoState()
    data class Error(val message: String) : IpInfoState()
}

@HiltViewModel
class MainViewModel @Inject constructor(
    private val tunnelController: TunnelController,
    private val healthMonitor: HealthMonitor,
    private val settingsRepository: SettingsRepository,
    private val urnetworkBridge: UrnetworkSdkBridge,
    private val ipInfoProvider: IpInfoProvider,
    private val enginePlugins: Set<@JvmSuppressWildcards EnginePlugin>,
) : ViewModel() {

    private val exitNodeResolver = ExitNodeResolver(ipInfoProvider)

    val state: StateFlow<TunnelState> =
        tunnelController.state.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = TunnelState.Idle,
        )

    val stats: StateFlow<TunnelStats?> =
        tunnelController.stats.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    val stagnant: StateFlow<Boolean> =
        tunnelController.stagnant.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false,
        )

    val killswitchActive: StateFlow<Boolean> =
        tunnelController.killswitchActive.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false,
        )

    val switching: StateFlow<SwitchingTransition?> =
        tunnelController.switching.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    val isReconnecting: StateFlow<Boolean> = tunnelController.state
        .runningFold<TunnelState, Pair<Boolean, TunnelState>>(false to TunnelState.Idle) { acc, cur ->
            val (reconn, prev) = acc
            val next = when (cur) {
                is TunnelState.Idle,
                is TunnelState.Disconnecting,
                is TunnelState.Connected,
                -> false
                else -> prev is TunnelState.Connected || reconn
            }
            next to cur
        }
        .map { it.first }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false,
        )

    val healthStatus: StateFlow<HealthMonitor.Status> =
        healthMonitor.status.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = HealthMonitor.Status.UNKNOWN,
        )

    val manualEngine: StateFlow<EngineId?> =
        settingsRepository.settings
            .map { it.manualEngine }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = null,
            )

    val trafficMode: StateFlow<TrafficMode> =
        settingsRepository.settings
            .map { it.trafficMode }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = TrafficMode.TUN,
            )

    val engineAutoPriority: StateFlow<List<EngineId>> =
        settingsRepository.settings
            .map { it.engineAutoPriority }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY,
            )

    private val _speedHistory = MutableStateFlow<List<SpeedSample>>(emptyList())
    val speedHistory: StateFlow<List<SpeedSample>> = _speedHistory.asStateFlow()
    private var speedHistorySession: TunnelController.ConnectedSession? = null

    private val _ipInfo = MutableStateFlow<IpInfoState>(IpInfoState.Idle)
    private var ipLookupJob: Job? = null
    private var ipLookupSession: TunnelController.ConnectedSession? = null

    val ipInfo: StateFlow<IpInfoState> = _ipInfo.asStateFlow()

    private val urnetworkLocationOverride = combine(
        _ipInfo.subscriptionCount,
        tunnelController.connectedSession,
    ) { observers, session ->
        session?.takeIf { observers > 0 && it.engineId == EngineId.URNETWORK }
    }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    val currentEngineDegraded: StateFlow<Boolean> = tunnelController.state
        .flatMapLatest { s ->
            if (s is TunnelState.Connected && s.engineId in DEGRADATION_TRACKED_ENGINES) {
                val plugin = enginePlugins.firstOrNull { it.id == s.engineId }
                plugin?.stats()?.map { it.activeConnections == 0 } ?: flowOf(false)
            } else {
                flowOf(false)
            }
        }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false,
        )

    val powerDiscState: StateFlow<PowerDiscState> = combine(
        tunnelController.state,
        tunnelController.switching,
        currentEngineDegraded,
    ) { s, sw, degraded ->
        when {
            sw != null -> PowerDiscState.Switching
            s is TunnelState.Connected && degraded -> PowerDiscState.Switching
            s is TunnelState.Connected -> PowerDiscState.Connected
            s is TunnelState.Probing || s is TunnelState.Connecting -> PowerDiscState.Connecting
            else -> PowerDiscState.Off
        }
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = PowerDiscState.Off,
        )

    val urnetworkPeerCount: StateFlow<Int> = flow {
        while (true) {
            val s = tunnelController.state.value
            val active = s is TunnelState.Connected &&
                s.engineId == EngineId.URNETWORK &&
                runCatching { urnetworkBridge.isRunning() }.getOrDefault(false)
            emit(if (active) runCatching { urnetworkBridge.peerCount() }.getOrDefault(0) else 0)
            delay(URNETWORK_PEER_POLL_MS)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(URNETWORK_PEER_POLL_KEEP_MS),
        initialValue = 0,
    )

    val urnetworkPeerSearchSeconds: StateFlow<Int> = flow {
        var seconds = 0
        var graceTicks = 0
        while (true) {
            val s = tunnelController.state.value
            val active = s is TunnelState.Connected &&
                s.engineId == EngineId.URNETWORK &&
                runCatching { urnetworkBridge.isRunning() }.getOrDefault(false)
            val peers = if (active) runCatching { urnetworkBridge.peerCount() }.getOrDefault(0) else 0
            when {
                !active -> {
                    seconds = 0
                    graceTicks = 0
                }
                peers > 0 -> {
                    seconds = 0
                }
                else -> {
                    graceTicks++
                    if (graceTicks > URNETWORK_STARTUP_GRACE_TICKS) seconds++ else seconds = 0
                }
            }
            emit(seconds)
            delay(URNETWORK_SEARCH_TICK_MS)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(URNETWORK_PEER_POLL_KEEP_MS),
        initialValue = 0,
    )

    init {
        restoreSpeedHistory()
        viewModelScope.launch {
            combine(
                tunnelController.connectedSession,
                tunnelController.stats,
                tunnelController.switching,
            ) { _, _, _ -> Unit }.collect { updateSpeedHistory() }
        }
        viewModelScope.launch {
            urnetworkLocationOverride.collectLatest { session ->
                if (session == null) return@collectLatest
                while (true) {
                    delay(URNETWORK_LOCATION_POLL_MS)
                    val lookup = ipLookupJob
                    if (lookup?.isActive == true) continue
                    val result = resolveOnce(session.engineId, 0)
                    if (!currentCoroutineContext().isActive ||
                        session !== tunnelController.connectedSession.value ||
                        lookup !== ipLookupJob
                    ) {
                        continue
                    }
                    if (result is IpInfoState.Loaded || result is IpInfoState.AutoSelected) {
                        _ipInfo.value = result
                    }
                }
            }
        }
        viewModelScope.launch {
            tunnelController.connectedSession.collect { session ->
                if (session != null) {
                    if (ipLookupSession !== session) startIpLookup(session, warmup = true)
                } else {
                    ipLookupJob?.cancel()
                    ipLookupJob = null
                    ipLookupSession = null
                    _ipInfo.value = IpInfoState.Idle
                }
            }
        }
    }

    fun refreshIpInfo() {
        viewModelScope.launch {
            val session = tunnelController.connectedSession.value ?: return@launch
            startIpLookup(session, warmup = false)
        }
    }

    private fun startIpLookup(session: TunnelController.ConnectedSession, warmup: Boolean) {
        ipLookupJob?.cancel()
        ipLookupSession = session
        _ipInfo.value = IpInfoState.Loading
        ipLookupJob = viewModelScope.launch {
            if (warmup) {
                Log.i(
                    IP_TAG,
                    "warmup begin engine=${session.engineId} port=${session.socksPort} delay=${IP_INFO_WARMUP_MS}ms",
                )
                delay(IP_INFO_WARMUP_MS)
                Log.i(IP_TAG, "warmup done - resolve IP")
            }
            if (tunnelController.connectedSession.value !== session) return@launch
            val result = resolveIpInfoWithRetry(session.engineId, session.socksPort)
            // A provider may finish a blocking lookup after cancellation, including on a reused port.
            if (!isActive || tunnelController.connectedSession.value !== session) return@launch
            when (result) {
                is IpInfoState.Loaded -> Log.i(IP_TAG, "resolve ok country=${result.info.country}")
                is IpInfoState.Error -> PersistentLoggers.warn(IP_TAG, "resolve error: ${result.message}")
                else -> Unit
            }
            _ipInfo.value = result
        }
    }

    private fun restoreSpeedHistory() {
        val session = tunnelController.connectedSession.value ?: return
        if (tunnelController.switching.value != null) return
        val stats = tunnelController.stats.value ?: return
        if (stats.sessionStartMs <= 0L) return
        val cached = synchronized(speedHistoryLock) {
            if (cachedSpeedHistorySession === session) cachedSpeedHistory else emptyList()
        }
        val restored = cached.ifEmpty {
            buildSpeedHistoryFromSessionTotals(stats, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        }
        if (restored.isNotEmpty() && tunnelController.connectedSession.value === session) {
            speedHistorySession = session
            _speedHistory.value = restored.takeLast(MAX_SPEED_HISTORY_POINTS)
        }
    }

    private fun updateSpeedHistory() {
        val session = tunnelController.connectedSession.value
        val stats = tunnelController.stats.value
        if (session !== tunnelController.connectedSession.value) return
        if (session == null || stats == null || tunnelController.switching.value != null) {
            if (_speedHistory.value.isNotEmpty()) {
                cacheSpeedHistory(speedHistorySession, emptyList())
                _speedHistory.value = emptyList()
            }
            speedHistorySession = null
            return
        }
        val prev = if (session === speedHistorySession) _speedHistory.value else emptyList()
        val sample = SpeedSample(System.currentTimeMillis(), stats.bpsIn.toFloat(), stats.bpsOut.toFloat())
        val next = appendLiveSpeedSample(prev, sample, MAX_SPEED_HISTORY_POINTS)
        speedHistorySession = session
        _speedHistory.value = next
        cacheSpeedHistory(session, next)
    }

    private suspend fun resolveIpInfoWithRetry(engineId: EngineId, socksPort: Int): IpInfoState {
        var lastError: String? = null
        repeat(IP_INFO_RETRY_ATTEMPTS) { attempt ->
            when (val s = resolveOnce(engineId, socksPort)) {
                is IpInfoState.Loaded -> return s
                is IpInfoState.AutoSelected -> return s
                is IpInfoState.Error -> {
                    lastError = s.message
                    PersistentLoggers.warn(
                        IP_TAG,
                        "resolve attempt=${attempt + 1}/$IP_INFO_RETRY_ATTEMPTS engine=$engineId port=$socksPort failed: ${s.message}",
                    )
                }
                else -> Unit
            }
            if (attempt < IP_INFO_RETRY_ATTEMPTS - 1) {
                delay(IP_INFO_RETRY_DELAY_MS)
            }
        }
        return IpInfoState.Error(lastError ?: "unknown")
    }

    private suspend fun resolveOnce(engineId: EngineId?, socksPort: Int): IpInfoState {
        val plugin = engineId?.let { id -> enginePlugins.firstOrNull { it.id == id } }
        val strategy = when {
            engineId == null -> ExitNodeStrategy.DirectHttp
            plugin == null -> ExitNodeStrategy.Unavailable("engine plugin unavailable")
            else -> try {
                plugin.exitNodeStrategy(socksPort)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                PersistentLoggers.warn(
                    IP_TAG,
                    "exit route discovery failed engine=$engineId port=$socksPort",
                    failure,
                )
                ExitNodeStrategy.Unavailable("exit route discovery failed (${failure.javaClass.simpleName})")
            }
        }
        PersistentLoggers.debug(
            IP_TAG,
            "resolve route engine=${engineId ?: "DIRECT"} strategy=${strategy.javaClass.simpleName} port=$socksPort",
        )
        return exitNodeResolver.resolve(strategy)
    }
    fun onConnectClick() = Unit

    fun onVpnPermissionGranted() = Unit

    fun onVpnPermissionDenied() {
        val current = state.value
        val engineId = when (current) {
            is TunnelState.Probing -> current.engineId ?: EngineId.BYEDPI
            is TunnelState.Connecting -> current.engineId
            else -> null
        }
        if (engineId != null) {
            tunnelController.onEngineDied(engineId, "VPN permission denied")
        }
    }

    private var manualEngineSelectionJob: Job? = null
    private val manualSelectionOwner = Any()

    fun onManualEngineSelect(engine: EngineId?) {
        manualEngineSelectionJob?.cancel()
        manualEngineSelectionJob = viewModelScope.launch {
            val selection = try {
                val saved = settingsRepository.settings.first()
                val target = if (engine == EngineId.WARP || engine == EngineId.MASQUE) {
                    saved.warpTransport
                } else {
                    engine
                }
                if (saved.manualEngine == target) return@launch
                settingsRepository.setManualEngine(target)
                target
            } catch (_: IOException) {
                ensureActive()
                return@launch
            }
            ensureActive()
            tunnelController.onManualSelectionCommitted(manualSelectionOwner, selection)
        }
    }

    private companion object {
        const val IP_TAG = "MainViewModel.ip"
        const val MAX_SPEED_HISTORY_POINTS = 3_600
        const val SPEED_SAMPLE_INTERVAL_MS = 1_000L
        const val URNETWORK_PEER_POLL_MS = 2_000L
        const val URNETWORK_PEER_POLL_KEEP_MS = 5_000L
        const val URNETWORK_SEARCH_TICK_MS = 1_000L
        const val URNETWORK_STARTUP_GRACE_TICKS = 10
        const val IP_INFO_WARMUP_MS = 500L
        const val IP_INFO_RETRY_ATTEMPTS = 3
        const val IP_INFO_RETRY_DELAY_MS = 1_500L
        const val URNETWORK_LOCATION_POLL_MS = 4_000L
        val DEGRADATION_TRACKED_ENGINES = setOf(EngineId.WARP, EngineId.URNETWORK)
        val speedHistoryLock = Any()
        var cachedSpeedHistorySession: TunnelController.ConnectedSession? = null
        var cachedSpeedHistory: List<SpeedSample> = emptyList()

        fun cacheSpeedHistory(session: TunnelController.ConnectedSession?, history: List<SpeedSample>) {
            synchronized(speedHistoryLock) {
                if (history.isEmpty() && cachedSpeedHistorySession !== session) return
                cachedSpeedHistorySession = session
                cachedSpeedHistory = history
            }
        }

        fun buildSpeedHistoryFromSessionTotals(stats: TunnelStats, now: Long, elapsedNow: Long): List<SpeedSample> {
            val sessionStartMs = stats.sessionStartMs
            if (sessionStartMs <= 0L) return emptyList()
            val wallDurationMs = now - sessionStartMs
            val durationMs = stats.sessionStartElapsedMs?.let { elapsedNow - it } ?: wallDurationMs
            if (durationMs <= 0L) return emptyList()
            val rxBps = stats.rxBytes * 1000f / durationMs
            val txBps = stats.txBytes * 1000f / durationMs
            // After a visible wall-clock correction, only the current timestamp is trustworthy.
            // Keep the measured session average without backfilling a fabricated wall-clock window.
            if (wallDurationMs <= 0L ||
                kotlin.math.abs(wallDurationMs - durationMs) >= SPEED_SAMPLE_INTERVAL_MS
            ) {
                return listOf(SpeedSample(now, rxBps, txBps))
            }
            val pointCount = (durationMs / SPEED_SAMPLE_INTERVAL_MS)
                .coerceIn(1L, MAX_SPEED_HISTORY_POINTS.toLong())
                .toInt()
            val firstTs = (now - (pointCount - 1L) * SPEED_SAMPLE_INTERVAL_MS).coerceAtLeast(sessionStartMs)
            return List(pointCount) { i ->
                SpeedSample(firstTs + i * SPEED_SAMPLE_INTERVAL_MS, rxBps, txBps)
            }
        }
    }
}
