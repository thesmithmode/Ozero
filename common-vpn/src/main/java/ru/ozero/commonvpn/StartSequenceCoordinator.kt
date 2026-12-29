package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.commonvpn.split.LanRoutes
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.ChainResult
import ru.ozero.enginescore.ChainStep
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineChains
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// The service main thread and startup worker must agree on which kind of session is being built.
internal class PlatformVpnRequest {
    private var required = false
    private var chosen: TrafficMode? = null

    @Synchronized
    fun requireTunnel(): Boolean {
        val replaceProxy = !required && chosen == TrafficMode.PROXY
        required = true
        return replaceProxy
    }

    @Synchronized
    fun select(saved: SettingsModel): SettingsModel {
        val effective = if (required && saved.trafficMode != TrafficMode.TUN) {
            saved.copy(trafficMode = TrafficMode.TUN)
        } else {
            saved
        }
        chosen = effective.trafficMode
        return effective
    }

    @Synchronized
    fun clear() {
        required = false
        chosen = null
    }
}

class StartSequenceState(
    val tunFdRef: AtomicReference<ParcelFileDescriptor?>,
    val tunIfaceNameRef: AtomicReference<String?>,
    val lockdownStartupFdRef: AtomicReference<ParcelFileDescriptor?>,
    val sessionStartMsRef: AtomicReference<Long>,
    val sessionIdRef: AtomicReference<Long>,
    val stopping: AtomicBoolean,
) {
    internal val platformRequest = PlatformVpnRequest()
}

internal fun TunSpec.forSplitMode(mode: SplitTunnelMode): TunSpec =
    if (mode != SplitTunnelMode.BYPASS_LAN) {
        this
    } else {
        copy(
            routeAllV4 = false,
            routeCidrsV4 = emptyList(),
            routeAllV6 = false,
            routeCidrsV6 = if (routeAllV6) {
                LanRoutes.BYPASS_LAN_IPV6.map { "${it.address}/${it.prefix}" }
            } else {
                routeCidrsV6
            },
        )
    }

class StartSequenceCollaborators(
    val enginePlugins: Set<EnginePlugin>,
    val chainOrchestrator: ChainOrchestrator,
    val tunnelController: TunnelController,
    val tunnelGateway: HevTunnelGateway,
    val healthMonitor: HealthMonitor,
    val tunBuilderHelper: TunBuilderHelper,
    val engineWatchdog: EngineWatchdogCoordinator,
    val statsLogger: TunnelStatsLogger,
    val splitTunnelRulesProvider: SplitTunnelRulesProvider,
    val settingsRepository: SettingsRepository,
    val sessionStatsRecorder: SessionStatsRecorder,
)

@Suppress("TooManyFunctions")
class StartSequenceCoordinator(
    private val packageName: String,
    private val deps: StartSequenceCollaborators,
    private val state: StartSequenceState,
    private val killswitchSetter: (Boolean) -> Unit,
    private val stopVpnRequest: () -> Unit,
    private val attemptHistory: EngineAttemptHistory? = null,
    private val physicalNetwork: () -> Any? = { null },
    private val configRevision: () -> Long = { 0L },
    private val vpnPermissionGranted: () -> Boolean = { true },
) {
    private data class AutoRound(
        val engine: EngineId,
        val remaining: List<Pair<EngineId, EngineConfig>>,
        val settings: SettingsModel,
        val split: SplitTunnelConfig,
        val mode: TrafficMode,
        val killswitch: Boolean,
        val network: Any?,
        val revision: Long,
    )
    private val autoRound = AtomicReference<AutoRound?>(null)
    private val tunEstablisher = StartTunEstablisher(packageName, deps, state, stopVpnRequest)
    private val chainRuntime = StartChainRuntime(deps, state, tunEstablisher, stopVpnRequest)
    private var candidateEngineFailed = false

    suspend fun run(explicit: Boolean = false) {
        autoRound.set(null)
        if (state.stopping.get() || !chainRuntime.beginStartup()) return
        val revision = configRevision()
        val settings = readConfirmedSettings(explicit)
            ?.withSelectedWarpTransport()
            ?.let(state.platformRequest::select)
        if (state.stopping.get()) return
        val effectiveSettings = settings ?: run {
            PersistentLoggers.error(TAG, "Settings unavailable; startup aborted")
            stopVpnRequest()
            return
        }
        val splitConfig = readSplitConfig(effectiveSettings.splitMode) ?: run {
            PersistentLoggers.error(TAG, "Split tunnel settings unavailable; startup aborted")
            stopVpnRequest()
            return
        }
        if (state.stopping.get()) return
        val trafficMode = effectiveSettings.trafficMode
        val killswitch = effectiveSettings.killswitchEnabled
        killswitchSetter(trafficMode == TrafficMode.TUN && killswitch)
        if (!establishStartupLockdown(effectiveSettings, trafficMode, killswitch)) {
            if (!state.stopping.get()) {
                PersistentLoggers.error(TAG, "Startup protection unavailable; startup aborted")
                stopVpnRequest()
            }
            return
        }
        currentCoroutineContext().ensureActive()
        if (state.stopping.get()) return

        val manualEngine = effectiveSettings.manualEngine
        val network = physicalNetwork()
        val priority = if (manualEngine == null && network != null && attemptHistory != null) {
            attemptHistory.candidates(network, effectiveSettings.engineAutoPriority)
        } else {
            effectiveSettings.engineAutoPriority
        }
        val picks = resolveEnginePicks(effectiveSettings.copy(engineAutoPriority = priority), trafficMode, manualEngine)
        if (!state.stopping.get()) {
            if (picks.isEmpty()) {
                handleNoEnginePicks(manualEngine, effectiveSettings)
            } else {
                startCandidates(
                    picks, manualEngine, effectiveSettings, splitConfig, trafficMode, killswitch, network, revision,
                )
            }
        }
    }

    private suspend fun readConfirmedSettings(explicit: Boolean): SettingsModel? {
        return readStartupSetting {
            val settings = deps.settingsRepository.settings.first()
            if (settings.engineConfirmationRequired) {
                if (!explicit) {
                    PersistentLoggers.warn(TAG, "Select a replacement engine before automatic startup")
                    return@readStartupSetting null
                }
                deps.settingsRepository.confirmEngineSelection()
            }
            settings
        }
    }

    private suspend fun establishStartupLockdown(
        settings: SettingsModel,
        trafficMode: TrafficMode,
        killswitch: Boolean,
    ): Boolean {
        if (trafficMode != TrafficMode.TUN || !killswitch) return true
        if (state.lockdownStartupFdRef.get() != null) return true
        currentCoroutineContext().ensureActive()
        val fd = try {
            deps.tunBuilderHelper.buildTunBuilder(
                splitConfig = SplitTunnelConfig(),
                ipv6Enabled = settings.ipv6Enabled,
                customDnsServers = settings.customDnsServers,
                applyUnderlying = false,
            ).establish()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return false
        if (!state.lockdownStartupFdRef.compareAndSet(null, fd)) {
            runCatching { fd.close() }
            return false
        }
        val active = currentCoroutineContext().isActive
        if (state.stopping.get() || !active) {
            if (state.lockdownStartupFdRef.compareAndSet(fd, null)) runCatching { fd.close() }
            currentCoroutineContext().ensureActive()
            return false
        }
        PersistentLoggers.info(TAG, "instant lockdown TUN — engine pick pending")
        return true
    }

    private suspend fun resolveEnginePicks(
        settings: SettingsModel,
        trafficMode: TrafficMode,
        manualEngine: EngineId?,
    ): List<Pair<EngineId, EngineConfig>> {
        val autoPicks = if (manualEngine == null) {
            if (trafficMode == TrafficMode.TUN) {
                autoCandidates(settings, trafficMode)
            } else {
                autoCandidatesWithPreflight(settings, trafficMode)
            }
        } else {
            emptyList()
        }
        return if (manualEngine != null) {
            val cfg = buildEngineConfig(manualEngine, settings, trafficMode)
            if (cfg == null || !engineAllowedForTrafficMode(manualEngine, trafficMode)) {
                emptyList()
            } else {
                listOf(manualEngine to cfg)
            }
        } else {
            autoPicks
        }
    }

    private suspend fun handleNoEnginePicks(manualEngine: EngineId?, settings: SettingsModel) {
        val mode = if (manualEngine == null) "auto" else "manual"
        val targetForUi = resolveTargetForUi(manualEngine, settings)
        if (targetForUi == null) {
            PersistentLoggers.error(TAG, "no plugins registered — отказ старта")
        } else {
            PersistentLoggers.error(TAG, "no engine reachable ($mode mode) — отказ старта")
            deps.tunnelController.onProbing(targetForUi)
            deps.engineWatchdog.handleEngineFailure(targetForUi, "no engine reachable ($mode mode)")
            if (deps.tunnelController.killswitchActive.value) return
        }
        stopVpnRequest()
    }

    private suspend fun startCandidates(
        candidates: List<Pair<EngineId, EngineConfig>>,
        manualEngine: EngineId?,
        settings: SettingsModel,
        splitConfig: SplitTunnelConfig,
        trafficMode: TrafficMode,
        killswitch: Boolean,
        network: Any?,
        revision: Long,
    ) {
        val picks = candidates.distinctBy { it.first }
        picks.forEachIndexed { index, pick ->
            tunEstablisher.resetFailure()
            val isLast = index == picks.lastIndex
            val preserveTunOnFailure = shouldPreserveTunOnAutoRetry(manualEngine, isLast, trafficMode, killswitch) ||
                (trafficMode == TrafficMode.TUN && killswitch)
            candidateEngineFailed = false
            val success = startSingleEngineCandidate(
                activeEngineId = pick.first,
                activeConfig = pick.second,
                settings = settings,
                splitConfig = splitConfig,
                trafficMode = trafficMode,
                notifyFailure = manualEngine != null || isLast,
                preserveTunOnFailure = preserveTunOnFailure,
            )
            currentCoroutineContext().ensureActive()
            if (state.stopping.get()) return
            val networkStable = network != null && physicalNetwork() == network
            if (success) {
                val round = AutoRound(
                    pick.first, picks.drop(index + 1), settings,
                    splitConfig, trafficMode, killswitch, network, revision,
                )
                recordSuccessfulCandidate(round, manualEngine, networkStable)
                return
            }
            if (network != null && !networkStable) {
                deps.engineWatchdog.handleEngineFailure(pick.first, "network changed during startup")
                return
            }
            if (terminalTunFailure(killswitch, manualEngine)) {
                if (!isLast && !deps.engineWatchdog.handleEngineFailure(pick.first, "VPN interface unavailable")) {
                    stopVpnRequest()
                }
                return
            }
            if (!isLast) {
                val latest = readStartupSetting { deps.settingsRepository.settings.first() }
                val unchanged = sameAutoSettings(latest, settings) && configRevision() == revision
                val cleaned = chainRuntime.resetAfterAutoCandidateFailure(pick.first, preserveTunOnFailure)
                val canRetry = canRetryAuto(settings, network, revision)
                if (!cleaned || !unchanged || !canRetry) {
                    if (!state.stopping.get()) {
                        deps.tunnelController.onProbing(pick.first)
                        deps.engineWatchdog.handleEngineFailure(pick.first, "automatic retry interrupted")
                    }
                    return
                }
            }
            currentCoroutineContext().ensureActive()
            if (state.stopping.get()) return
            recordCandidateFailure(pick.first, network, revision)
        }
    }

    private fun recordCandidateFailure(engineId: EngineId, network: Any?, revision: Long) {
        if (network == null || !candidateEngineFailed || !chainRuntime.cleanupConfirmed) return
        if (configRevision() == revision && physicalNetwork() == network) attemptHistory?.failed(network, engineId)
    }

    private fun terminalTunFailure(killswitch: Boolean, manualEngine: EngineId?): Boolean {
        if (!tunEstablisher.terminalFailure) return false
        return killswitch || manualEngine != null || !runCatching(vpnPermissionGranted).getOrDefault(false)
    }

    private suspend fun canRetryAuto(settings: SettingsModel, network: Any?, revision: Long): Boolean {
        val latest = readStartupSetting { deps.settingsRepository.settings.first() }
        val unchanged = sameAutoSettings(latest, settings)
        val permissionLost = tunEstablisher.terminalFailure && !runCatching(vpnPermissionGranted).getOrDefault(false)
        if (permissionLost || configRevision() != revision) return false
        val networkStable = network == null || physicalNetwork() == network
        return unchanged && networkStable && !state.stopping.get()
    }

    private suspend fun recordSuccessfulCandidate(round: AutoRound, manualEngine: EngineId?, networkStable: Boolean) {
        val latest = readStartupSetting { deps.settingsRepository.settings.first() }
            ?.withSelectedWarpTransport()
            ?.let(state.platformRequest::select)
        val selectionChanged = latest == null || latest.manualEngine != manualEngine
        val priorityChanged = manualEngine == null && latest?.engineAutoPriority != round.settings.engineAutoPriority
        val networkChanged = round.network != null && !networkStable
        val connectionChanged = selectionChanged || priorityChanged || networkChanged
        if (connectionChanged || configRevision() != round.revision) {
            deps.engineWatchdog.handleEngineFailure(round.engine, "connection changed during startup")
            return
        }
        val network = round.network ?: return
        if (networkStable && configRevision() == round.revision) attemptHistory?.succeeded(network, round.engine)
        val canContinue = manualEngine == null && networkStable && round.remaining.isNotEmpty()
        if (canContinue && configRevision() == round.revision) {
            autoRound.set(round)
        }
    }

    /** Claims only one confirmed failure from the currently connected auto round. */
    fun claimConfirmedFailure(engineId: EngineId): (suspend () -> Unit)? {
        val round = autoRound.get() ?: return null
        if (round.engine != engineId || state.stopping.get()) return null
        val connected = deps.tunnelController.state.value as? TunnelState.Connected
        if (connected?.engineId != engineId || !autoRound.compareAndSet(round, null)) return null
        return { retryConfirmedFailure(engineId, round) }
    }

    private suspend fun retryConfirmedFailure(engineId: EngineId, round: AutoRound) {
        currentCoroutineContext().ensureActive()
        if (state.stopping.get()) return
        val network = round.network ?: return
        if (!retryAllowed(engineId, round, network, cleaned = false)) return
        chainRuntime.retireFailedSession()
        currentCoroutineContext().ensureActive()
        if (state.stopping.get()) return
        val preserveTun = round.mode == TrafficMode.TUN && round.killswitch
        if (!chainRuntime.resetAfterAutoCandidateFailure(engineId, preserveTun)) {
            if (!state.stopping.get()) deps.engineWatchdog.handleEngineFailure(engineId, "automatic cleanup failed")
            return
        }
        currentCoroutineContext().ensureActive()
        if (state.stopping.get()) return
        if (!retryAllowed(engineId, round, network, cleaned = true)) return
        attemptHistory?.failed(network, engineId)
        startCandidates(
            round.remaining, null, round.settings, round.split,
            round.mode, round.killswitch, round.network, round.revision,
        )
    }

    private suspend fun retryAllowed(engineId: EngineId, round: AutoRound, network: Any, cleaned: Boolean): Boolean {
        if (canRetryAuto(round.settings, network, round.revision)) return true
        if (state.stopping.get()) return false
        if (cleaned) deps.tunnelController.onProbing(engineId)
        deps.engineWatchdog.handleEngineFailure(engineId, "automatic retry interrupted")
        return false
    }

    private suspend fun startSingleEngineCandidate(
        activeEngineId: EngineId,
        activeConfig: EngineConfig,
        settings: SettingsModel,
        splitConfig: SplitTunnelConfig,
        trafficMode: TrafficMode,
        notifyFailure: Boolean,
        preserveTunOnFailure: Boolean,
    ): Boolean {
        if (state.stopping.get()) return false
        deps.tunnelController.onProbing(activeEngineId)
        val bridge = chainRuntime.policyBridgeConfig(activeEngineId, settings)
        val pairRequested = activeEngineId == EngineId.SINGBOX && settings.singboxUseByeDpiUpstream
        val prefix = if (pairRequested) {
            chainRuntime.prepareExplicitPrefix(activeEngineId, activeConfig, settings, notifyFailure)
                ?: return false
        } else {
            null
        }
        if (trafficMode == TrafficMode.PROXY) {
            return runSingleProxy(activeEngineId, activeConfig, bridge, notifyFailure, prefix)
        }
        val nativeTun = bridge == null && prefix == null && engineNeedsCustomTun(activeEngineId)
        val usesCustomTun = nativeTun || bridge != null
        val ipv6Enabled = settings.ipv6Enabled
        val established = chainRuntime.establishTunAndChain(
            activeEngineId = activeEngineId,
            activeConfig = activeConfig,
            splitConfig = splitConfig,
            ipv6Enabled = ipv6Enabled,
            customDns = settings.customDnsServers,
            usesCustomTun = nativeTun,
            bridge = bridge,
            notifyFailure = notifyFailure,
            prefix = prefix,
        ) ?: return false
        val fd = established.first
        val chainResult = established.second
        val routingEngineId = if (bridge != null) EngineId.SINGBOX else activeEngineId
        if (
            !chainRuntime.routeTrafficForEngine(
                activeEngineId,
                fd,
                chainResult.finalSocksPort,
                notifyFailure,
                preserveTunOnFailure,
                routingEngineId = routingEngineId,
                forceProxyTunnel = prefix != null,
            )
        ) {
            return false
        }

        if (!awaitEngineReady(activeEngineId) || !awaitLinkedEngines(prefix, bridge)) {
            chainRuntime.stopChainForRetry()
            // HEV is not a chain step. Stop it before retrying, without releasing the blocking TUN.
            if (prefix != null || !engineNeedsCustomTun(routingEngineId)) chainRuntime.stopHevForRetry()
            chainRuntime.reportEngineFailure(
                activeEngineId,
                "awaitReady fail — handshake/probe не подтверждён",
                notifyFailure,
            )
            return false
        }

        deps.tunnelController.onEngineStarted(activeEngineId, chainResult.finalSocksPort)
        val nowMs = System.currentTimeMillis()
        state.sessionStartMsRef.set(nowMs)
        state.sessionIdRef.set(
            runCatching { deps.sessionStatsRecorder.startSession(activeEngineId.name, nowMs) }.getOrDefault(-1L),
        )
        if (!usesCustomTun) {
            runCatching { deps.healthMonitor.start(chainResult.finalSocksPort) }
                .onFailure { t ->
                    if (t is CancellationException) throw t
                    PersistentLoggers.warn(TAG, "healthMonitor.start threw: ${t.message}")
                }
        }
        if (!usesCustomTun) deps.engineWatchdog.startHealthKillswitchWatcher(activeEngineId)
        val chained = prefix != null || bridge != null
        if (chained || needsRoutedProbe(activeEngineId, usesCustomTun)) {
            deps.engineWatchdog.startRoutedProbeWatchdog(activeEngineId, routingEngineId)
        } else if (usesCustomTun) {
            deps.engineWatchdog.startPeerWatchdog(activeEngineId)
        }
        deps.engineWatchdog.startStagnationWatchdog(activeEngineId)
        deps.statsLogger.start()
        return true
    }

    private suspend fun awaitLinkedEngines(prefix: EngineConfig?, bridge: EngineConfig.Singbox?): Boolean {
        if (prefix != null && !awaitEngineReady(EngineChains.singboxExplicitUpstream)) return false
        if (bridge != null && !awaitEngineReady(EngineId.SINGBOX)) return false
        return verifyExplicitPair(prefix != null)
    }

    private suspend fun verifyExplicitPair(paired: Boolean): Boolean {
        if (!paired) return true
        val routed = chainRuntime.probeExplicitPair()
        currentCoroutineContext().ensureActive()
        if (!routed) candidateEngineFailed = true
        return routed && !state.stopping.get()
    }

    private suspend fun runSingleProxy(
        engineId: EngineId,
        config: EngineConfig,
        bridge: EngineConfig.Singbox?,
        notifyFailure: Boolean,
        prefix: EngineConfig? = null,
    ): Boolean {
        val chainResult = chainRuntime.startChain(engineId, config, notifyFailure, bridge, prefix) ?: return false
        if (prefix != null && !awaitEngineReady(EngineChains.singboxExplicitUpstream)) {
            chainRuntime.stopChainForRetry()
            chainRuntime.reportEngineFailure(engineId, "upstream awaitReady fail", notifyFailure)
            return false
        }
        if (bridge != null && !awaitEngineReady(EngineId.SINGBOX)) {
            chainRuntime.stopChainForRetry()
            chainRuntime.reportEngineFailure(engineId, "routing proxy awaitReady fail", notifyFailure)
            return false
        }
        return finishProxyOnly(engineId, chainResult.finalSocksPort, notifyFailure, bridge != null, prefix != null)
    }

    private suspend fun finishProxyOnly(
        engineId: EngineId,
        socksPort: Int,
        notifyFailure: Boolean,
        bridged: Boolean,
        paired: Boolean,
    ): Boolean {
        if (socksPort <= 0) {
            chainRuntime.stopChainForRetry()
            chainRuntime.reportEngineFailure(engineId, "engine does not expose local proxy endpoint", notifyFailure)
            return false
        }
        if (!awaitEngineReady(engineId) || !verifyExplicitPair(paired)) {
            chainRuntime.stopChainForRetry()
            chainRuntime.reportEngineFailure(engineId, "proxy awaitReady fail", notifyFailure)
            return false
        }
        deps.tunnelController.onEngineStarted(engineId, socksPort)
        val nowMs = System.currentTimeMillis()
        state.sessionStartMsRef.set(nowMs)
        state.sessionIdRef.set(
            runCatching { deps.sessionStatsRecorder.startSession("${engineId.name}:PROXY", nowMs) }.getOrDefault(-1L),
        )
        runCatching { deps.healthMonitor.start(socksPort) }
            .onFailure { t ->
                if (t is CancellationException) throw t
                PersistentLoggers.warn(TAG, "proxy healthMonitor.start threw: ${t.message}")
            }
        deps.engineWatchdog.startHealthKillswitchWatcher(engineId)
        val needsWatchdog = paired || bridged || engineId == EngineId.OPERA
        if (needsWatchdog || needsRoutedProbe(engineId)) {
            deps.engineWatchdog.startRoutedProbeWatchdog(engineId, if (bridged) EngineId.SINGBOX else engineId)
        }
        deps.statsLogger.start()
        return true
    }

    private fun needsRoutedProbe(engineId: EngineId, usesCustomTun: Boolean = false): Boolean {
        if (usesCustomTun && engineId in setOf(EngineId.SINGBOX, EngineId.OPERA)) return true
        return deps.enginePlugins.firstOrNull { it.id == engineId }?.capabilities?.requiresRoutedProbe == true
    }

    suspend fun engineNeedsCustomTun(engineId: EngineId): Boolean {
        val plugin = deps.enginePlugins.firstOrNull { it.id == engineId } ?: return false
        return plugin is TunFdAcceptor
    }

    private suspend fun <T> readStartupSetting(read: suspend () -> T): T? =
        withTimeoutOrNull(SETTINGS_READ_TIMEOUT_MS) {
            try {
                read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun readSplitConfig(mode: SplitTunnelMode): SplitTunnelConfig? {
        val allowlist = if (mode == SplitTunnelMode.ALLOWLIST) {
            val r = readStartupSetting { deps.splitTunnelRulesProvider.allowlistPackages() }
            r ?: return null
        } else {
            emptySet()
        }
        val blocklist = if (mode == SplitTunnelMode.BLOCKLIST) {
            val r = readStartupSetting { deps.splitTunnelRulesProvider.blocklistPackages() }
            r ?: return null
        } else {
            emptySet()
        }
        return SplitTunnelConfig(mode = mode, allowlist = allowlist, blocklist = blocklist)
    }

    private suspend fun awaitEngineReady(engineId: EngineId): Boolean {
        val plugin = deps.enginePlugins.firstOrNull { it.id == engineId } ?: return true
        return when (val result = plugin.awaitReady()) {
            EnginePlugin.ReadyResult.Ready -> true
            is EnginePlugin.ReadyResult.Timeout -> {
                candidateEngineFailed = true
                PersistentLoggers.warn(
                    TAG,
                    "awaitReady timeout for $engineId: ${result.reason} → engineFailure (fast-fail)",
                )
                false
            }
        }
    }

    private suspend fun buildEngineConfig(
        engineId: EngineId,
        settings: SettingsModel,
        trafficMode: TrafficMode = TrafficMode.TUN,
    ): EngineConfig? {
        val plugin = deps.enginePlugins.firstOrNull { it.id == engineId } ?: return null
        val needsBridge = settings.routingConfigJson != null && engineId != EngineId.SINGBOX
        val bridgeUnavailable = !plugin.capabilities.providesLocalSocksWithoutUpstream ||
            deps.enginePlugins.none { it.id == EngineId.SINGBOX }
        if (needsBridge && bridgeUnavailable) return null
        val explicitPair = engineId == EngineId.SINGBOX && settings.singboxUseByeDpiUpstream
        return if (trafficMode == TrafficMode.PROXY || needsBridge || explicitPair) {
            plugin.buildProxyConfigAwaitingStorage(settings)
        } else {
            plugin.buildManualConfigAwaitingStorage(settings)
        }
    }

    private fun resolveTargetForUi(manualEngine: EngineId?, settings: SettingsModel): EngineId? {
        if (manualEngine != null) return manualEngine
        val pluginIds = deps.enginePlugins.mapTo(mutableSetOf()) { it.id }
        return settings.engineAutoPriority.firstOrNull { it in pluginIds }
            ?: pluginIds.firstOrNull()
    }

    private fun shouldPreserveTunOnAutoRetry(
        manualEngine: EngineId?,
        isLast: Boolean,
        trafficMode: TrafficMode,
        killswitch: Boolean,
    ): Boolean = manualEngine == null && !isLast && trafficMode == TrafficMode.TUN && killswitch

    private suspend fun autoCandidates(
        settings: SettingsModel,
        trafficMode: TrafficMode,
    ): List<Pair<EngineId, EngineConfig>> {
        val candidates = mutableListOf<Pair<EngineId, EngineConfig>>()
        for (id in settings.engineAutoPriority) {
            if (state.stopping.get()) return emptyList()
            if (!engineAllowedForTrafficMode(id, trafficMode)) continue
            val config = buildEngineConfig(id, settings, trafficMode) ?: continue
            candidates += id to config
        }
        return candidates
    }

    private suspend fun autoCandidatesWithPreflight(
        settings: SettingsModel,
        trafficMode: TrafficMode,
    ): List<Pair<EngineId, EngineConfig>> {
        val candidates = autoCandidates(settings, trafficMode)
        return StartCandidatePreflight(deps, state).filter(candidates)
    }

    private fun engineAllowedForTrafficMode(engineId: EngineId, trafficMode: TrafficMode): Boolean {
        if (trafficMode == TrafficMode.TUN) return true
        return deps.enginePlugins.firstOrNull { it.id == engineId }
            ?.capabilities
            ?.providesLocalSocksWithoutUpstream == true
    }

    companion object {
        private const val TAG = "StartSequenceCoordinator"
        const val SETTINGS_READ_TIMEOUT_MS = 1_500L
        const val CHAIN_START_TIMEOUT_MS = EngineStartupBudget.DEFAULT_CHAIN_TIMEOUT_MS
        const val PREFLIGHT_HARD_TIMEOUT_MS = 7_000L

        internal fun chainStartTimeoutMs(engineId: EngineId): Long = EngineStartupBudget.chainTimeoutMs(engineId)
    }
}

private class StartChainRuntime(
    private val deps: StartSequenceCollaborators,
    private val state: StartSequenceState,
    private val tunEstablisher: StartTunEstablisher,
    private val stopVpnRequest: () -> Unit,
) {
    private var cleanupFailed = false
    private var hevMayBeRunning = false

    val cleanupConfirmed: Boolean get() = !cleanupFailed && !hevMayBeRunning

    fun beginStartup(): Boolean {
        if (cleanupFailed) return false
        hevMayBeRunning = false
        tunEstablisher.resetFailure()
        return true
    }

    suspend fun retireFailedSession() {
        deps.engineWatchdog.cancelWatchers()
        runCatching { deps.healthMonitor.stop() }
        deps.statsLogger.cancel()
        val record = deps.sessionStatsRecorder.claimSessionEnd(
            state.sessionIdRef, state.sessionStartMsRef, deps.tunnelController, SessionStatsRecorder.Status.FAILED,
        )
        if (record != null) withContext(NonCancellable) { record() }
    }

    suspend fun probeExplicitPair(): Boolean {
        val singbox = deps.enginePlugins.firstOrNull { it.id == EngineId.SINGBOX } ?: return false
        return try {
            singbox.probe() is ProbeResult.Success
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun prepareExplicitPrefix(
        activeEngineId: EngineId,
        activeConfig: EngineConfig,
        settings: SettingsModel,
        notifyFailure: Boolean,
    ): EngineConfig? {
        val byedpi = deps.enginePlugins.firstOrNull { it.id == EngineChains.singboxExplicitUpstream }
        val singbox = deps.enginePlugins.firstOrNull { it.id == EngineId.SINGBOX }
        val pairUnavailable = byedpi?.capabilities?.providesLocalSocksWithoutUpstream != true ||
            singbox?.capabilities?.supportsUpstreamSocks != true
        val incompatibleRouting = (activeConfig as? EngineConfig.Singbox)?.routingConfigJson != null
        val incompatibleChain = (activeConfig as? EngineConfig.Singbox)?.let {
            it.autoSelectBeanBlobs.isEmpty() &&
                (it.chainBeanBlobs.isNotEmpty() || it.chainProfileIds.isNotEmpty() ||
                    it.missingChainProfileIds.isNotEmpty())
        } == true
        if (pairUnavailable || incompatibleRouting || incompatibleChain) {
            reportEngineFailure(activeEngineId, "chain unavailable", notifyFailure)
            return null
        }
        return byedpi?.buildProxyConfigAwaitingStorage(settings) ?: run {
            reportEngineFailure(activeEngineId, "chain configuration unavailable", notifyFailure)
            null
        }
    }

    fun policyBridgeConfig(engineId: EngineId, settings: SettingsModel): EngineConfig.Singbox? {
        val policy = settings.routingConfigJson ?: return null
        if (engineId == EngineId.SINGBOX) return null
        return EngineConfig.Singbox(
            beanBlob = ByteArray(0),
            protocolType = 0,
            proxyMode = settings.trafficMode == TrafficMode.PROXY,
            dnsServers = settings.customDnsServers,
            ipv6Enabled = settings.ipv6Enabled,
            routingConfigJson = policy,
            localSocksBridge = true,
        )
    }

    suspend fun establishTunAndChain(
        activeEngineId: EngineId,
        activeConfig: EngineConfig,
        splitConfig: SplitTunnelConfig,
        ipv6Enabled: Boolean,
        customDns: List<String>,
        usesCustomTun: Boolean,
        bridge: EngineConfig.Singbox?,
        notifyFailure: Boolean = true,
        prefix: EngineConfig? = null,
    ): Pair<ParcelFileDescriptor, ChainResult.Success>? {
        if (usesCustomTun) {
            val tun = tunEstablisher.establishTunForEngine(activeEngineId, splitConfig, ipv6Enabled, notifyFailure)
                ?: return null
            state.lockdownStartupFdRef.getAndSet(null)?.runCatching { close() }
            if (state.stopping.get()) {
                runCatching { tun.close() }
                state.tunFdRef.compareAndSet(tun, null)
                return null
            }
            val chain = startChain(activeEngineId, activeConfig, notifyFailure) ?: return null
            return tun to chain
        }
        val chain = startChain(activeEngineId, activeConfig, notifyFailure, bridge, prefix) ?: return null
        val tun = tunEstablisher.establishTun(splitConfig, ipv6 = ipv6Enabled, customDns = customDns) ?: run {
            stopChainForRetry()
            if (notifyFailure) {
                val retained = deps.engineWatchdog.handleEngineFailure(
                    activeEngineId, "establishTun fail after startChain",
                )
                if (!retained) stopVpnRequest()
            }
            return null
        }
        state.lockdownStartupFdRef.getAndSet(null)?.runCatching { close() }
        if (state.stopping.get()) {
            runCatching { tun.close() }
            state.tunFdRef.compareAndSet(tun, null)
            stopChainForRetry()
            return null
        }
        return tun to chain
    }

    suspend fun startChain(
        engineId: EngineId,
        config: EngineConfig,
        notifyFailure: Boolean = true,
        bridge: EngineConfig.Singbox? = null,
        prefix: EngineConfig? = null,
    ): ChainResult.Success? {
        val timeoutMs = StartSequenceCoordinator.chainStartTimeoutMs(engineId) +
            (if (bridge != null) BRIDGE_START_TIMEOUT_MS else 0L) +
            (if (bridge == null && prefix != null) BRIDGE_START_TIMEOUT_MS else 0L)
        val chainResult = withTimeoutOrNull(timeoutMs) {
            try {
                val steps = buildList {
                    if (prefix != null) add(ChainStep(EngineChains.singboxExplicitUpstream, prefix))
                    add(ChainStep(engineId, config))
                    if (bridge != null) add(ChainStep(EngineId.SINGBOX, bridge))
                }
                deps.chainOrchestrator.start(steps)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.error(TAG, "chain.start threw: ${t.javaClass.simpleName}")
                null
            }
        }
        Log.i(TAG, "chain started=${chainResult is ChainResult.Success} engineId=$engineId")
        if (chainResult !is ChainResult.Success) {
            val reason = when (chainResult) {
                is ChainResult.Failure -> chainResult.reason
                else -> "timeout"
            }
            reportEngineFailure(engineId, reason, notifyFailure)
            return null
        }
        deps.tunnelController.onConnecting(engineId)
        return chainResult
    }

    suspend fun routeTrafficForEngine(
        engineId: EngineId,
        fd: ParcelFileDescriptor,
        socksPort: Int,
        notifyFailure: Boolean = true,
        preserveTunOnFailure: Boolean = false,
        routingEngineId: EngineId = engineId,
        forceProxyTunnel: Boolean = false,
    ): Boolean {
        if (forceProxyTunnel) return startNativeTunnel(engineId, fd, socksPort, notifyFailure)
        val engine = deps.enginePlugins.firstOrNull { it.id == routingEngineId }
        if (engine is TunFdAcceptor) {
            val rawDupFd = fd.dup().detachFd()
            val result = try {
                engine.attachTun(rawDupFd)
            } catch (cancelled: CancellationException) {
                runCatching { ParcelFileDescriptor.adoptFd(rawDupFd).close() }
                throw cancelled
            } catch (t: Throwable) {
                runCatching { ParcelFileDescriptor.adoptFd(rawDupFd).close() }
                if (!preserveTunOnFailure) runCatching { state.tunFdRef.getAndSet(null)?.close() }
                PersistentLoggers.error(TAG, "attachTun threw: ${t.message}")
                if (notifyFailure) deps.chainOrchestrator.stop() else stopChainForRetry()
                reportEngineFailure(engineId, "attachTun threw: ${t.message}", notifyFailure)
                return false
            }
            return when (result) {
                TunAttachResult.Success -> {
                    if (state.stopping.get()) {
                        deps.chainOrchestrator.stop()
                        runCatching { state.tunFdRef.getAndSet(null)?.close() }
                        false
                    } else {
                        true
                    }
                }
                is TunAttachResult.Failure -> {
                    runCatching { ParcelFileDescriptor.adoptFd(rawDupFd).close() }
                    if (!preserveTunOnFailure) runCatching { state.tunFdRef.getAndSet(null)?.close() }
                    PersistentLoggers.error(TAG, "attachTun failed: ${result.reason}")
                    if (notifyFailure) deps.chainOrchestrator.stop() else stopChainForRetry()
                    reportEngineFailure(engineId, "attachTun: ${result.reason}", notifyFailure)
                    false
                }
            }
        }
        return startNativeTunnel(engineId, fd, socksPort, notifyFailure)
    }

    private suspend fun startNativeTunnel(
        engineId: EngineId,
        fd: ParcelFileDescriptor,
        socksPort: Int,
        notifyFailure: Boolean = true,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val code = try {
            hevMayBeRunning = true
            deps.tunnelGateway.start(
                HevTunnelConfig(tunPfd = fd, socksAddress = "127.0.0.1", socksPort = socksPort),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            PersistentLoggers.error(TAG, "tunnelGateway.start threw: ${t.message}")
            stopChainForRetry()
            reportEngineFailure(engineId, "tunnel threw: ${t.message}", notifyFailure)
            return false
        }
        currentCoroutineContext().ensureActive()
        if (state.stopping.get()) return false
        if (code != 0) {
            PersistentLoggers.error(TAG, "tunnel start failed code=$code")
            stopChainForRetry()
            reportEngineFailure(engineId, "tunnel code=$code", notifyFailure)
            return false
        }
        return true
    }

    fun reportEngineFailure(
        engineId: EngineId,
        reason: String,
        notifyFailure: Boolean,
    ) {
        if (notifyFailure) {
            deps.engineWatchdog.handleEngineFailure(engineId, reason)
        } else {
            PersistentLoggers.warn(TAG, "auto-mode candidate failed engine=$engineId reason=$reason")
        }
    }

    suspend fun stopChainForRetry() {
        if (cleanupFailed) return
        cleanupFailed = try {
            !deps.chainOrchestrator.stopForRetry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true
        }
    }

    suspend fun stopHevForRetry() {
        if (!hevMayBeRunning) return
        val stopped = CompletableDeferred<Boolean>()
        Thread({
            stopped.complete(runCatching { deps.tunnelGateway.stop() }.isSuccess)
        }, "ozero-hev-retry-stop").apply { isDaemon = true }.start()
        val completed = withContext(Dispatchers.IO) {
            withTimeoutOrNull(HEV_STOP_TIMEOUT_MS) { stopped.await() }
        }
        if (completed == true) {
            hevMayBeRunning = false
        } else {
            cleanupFailed = true
        }
    }

    suspend fun resetAfterAutoCandidateFailure(
        engineId: EngineId,
        preserveTunOnFailure: Boolean,
    ): Boolean {
        PersistentLoggers.warn(TAG, "auto-mode: retry next candidate after $engineId failure")
        stopChainForRetry()
        stopHevForRetry()
        if (cleanupFailed || state.stopping.get()) return false
        if (!preserveTunOnFailure) runCatching { state.tunFdRef.getAndSet(null)?.close() }
        val state = deps.tunnelController.state.value
        if (state is TunnelState.Connected || state is TunnelState.Connecting || state is TunnelState.Probing) {
            deps.tunnelController.onDisconnecting()
        }
        deps.tunnelController.reset()
        return true
    }

    private companion object {
        const val TAG = "StartSequenceCoordinator"
        const val BRIDGE_START_TIMEOUT_MS = 60_000L
        const val HEV_STOP_TIMEOUT_MS = 7_000L
    }
}

private fun sameAutoSettings(latest: SettingsModel?, expected: SettingsModel): Boolean =
    latest != null &&
        latest.manualEngine == null &&
        latest.copy(trafficMode = expected.trafficMode) == expected
