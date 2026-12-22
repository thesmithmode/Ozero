package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.commonvpn.split.LanRoutes
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.commonvpn.split.TunBuilderConfigurator
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.ChainResult
import ru.ozero.enginescore.ChainStep
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.SocketProtector
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class StartSequenceState(
    val tunFdRef: AtomicReference<ParcelFileDescriptor?>,
    val tunIfaceNameRef: AtomicReference<String?>,
    val lockdownStartupFdRef: AtomicReference<ParcelFileDescriptor?>,
    val sessionStartMsRef: AtomicReference<Long>,
    val sessionIdRef: AtomicReference<Long>,
    val stopping: AtomicBoolean,
)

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
) {

    suspend fun run() {
        if (state.stopping.get()) return
        val settings = readStartupSetting { deps.settingsRepository.settings.first() }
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
        establishStartupLockdown(effectiveSettings, trafficMode, killswitch)

        val manualEngine = effectiveSettings.manualEngine
        val picks = resolveEnginePicks(effectiveSettings, trafficMode, manualEngine)
        if (state.stopping.get()) return
        if (picks.isEmpty()) {
            handleNoEnginePicks(manualEngine, effectiveSettings)
            return
        }
        startCandidates(picks, manualEngine, effectiveSettings, splitConfig, trafficMode, killswitch)
    }

    private suspend fun establishStartupLockdown(
        settings: SettingsModel,
        trafficMode: TrafficMode,
        killswitch: Boolean,
    ) {
        if (trafficMode == TrafficMode.TUN && killswitch) {
            runCatching {
                deps.tunBuilderHelper.buildTunBuilder(
                    splitConfig = SplitTunnelConfig(),
                    ipv6Enabled = settings.ipv6Enabled,
                    customDnsServers = settings.customDnsServers,
                    applyUnderlying = false,
                ).establish()
            }
                .onSuccess { fd ->
                    if (fd != null) {
                        state.lockdownStartupFdRef.set(fd)
                        PersistentLoggers.info(TAG, "instant lockdown TUN — engine pick pending")
                    }
                }
                .onFailure { PersistentLoggers.error(TAG, "lockdown startup TUN failed: ${it.message}") }
        }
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
        picks: List<Pair<EngineId, EngineConfig>>,
        manualEngine: EngineId?,
        settings: SettingsModel,
        splitConfig: SplitTunnelConfig,
        trafficMode: TrafficMode,
        killswitch: Boolean,
    ) {
        picks.forEachIndexed { index, pick ->
            val isLast = index == picks.lastIndex
            val preserveTunOnFailure = shouldPreserveTunOnAutoRetry(manualEngine, isLast, trafficMode, killswitch)
            val success = startSingleEngineCandidate(
                activeEngineId = pick.first,
                activeConfig = pick.second,
                settings = settings,
                splitConfig = splitConfig,
                trafficMode = trafficMode,
                notifyFailure = manualEngine != null || isLast,
                preserveTunOnFailure = preserveTunOnFailure,
            )
            if (success || state.stopping.get()) return
            if (!isLast) resetAfterAutoCandidateFailure(pick.first, preserveTunOnFailure)
        }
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
        val bridge = policyBridgeConfig(activeEngineId, settings)
        if (trafficMode == TrafficMode.PROXY) {
            return runSingleProxy(activeEngineId, activeConfig, bridge, notifyFailure)
        }
        val nativeTun = bridge == null && engineNeedsCustomTun(activeEngineId)
        val usesCustomTun = nativeTun || bridge != null
        val ipv6Enabled = settings.ipv6Enabled
        val established = establishTunAndChain(
            activeEngineId = activeEngineId,
            activeConfig = activeConfig,
            splitConfig = splitConfig,
            ipv6Enabled = ipv6Enabled,
            customDns = settings.customDnsServers,
            usesCustomTun = nativeTun,
            bridge = bridge,
            notifyFailure = notifyFailure,
        ) ?: return false
        val fd = established.first
        val chainResult = established.second
        if (
            !routeTrafficForEngine(
                activeEngineId,
                fd,
                chainResult.finalSocksPort,
                notifyFailure,
                preserveTunOnFailure,
                routingEngineId = if (bridge != null) EngineId.SINGBOX else activeEngineId,
            )
        ) {
            return false
        }

        if (!awaitEngineReady(activeEngineId) || (bridge != null && !awaitEngineReady(EngineId.SINGBOX))) {
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(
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
        val customRoutedProbe = bridge != null ||
            (usesCustomTun && activeEngineId in setOf(EngineId.SINGBOX, EngineId.OPERA))
        if (customRoutedProbe || activeEngineId.manualStandaloneOnly || needsRoutedProbe(activeEngineId)) {
            deps.engineWatchdog.startRoutedProbeWatchdog(
                activeEngineId,
                if (bridge != null) EngineId.SINGBOX else activeEngineId,
            )
        } else if (usesCustomTun) {
            deps.engineWatchdog.startPeerWatchdog(activeEngineId)
        }
        deps.engineWatchdog.startStagnationWatchdog(activeEngineId)
        deps.statsLogger.start()
        return true
    }

    private suspend fun runSingleProxy(
        engineId: EngineId,
        config: EngineConfig,
        bridge: EngineConfig.Singbox?,
        notifyFailure: Boolean,
    ): Boolean {
        val chainResult = startChain(engineId, config, notifyFailure, bridge) ?: return false
        if (bridge != null && !awaitEngineReady(EngineId.SINGBOX)) {
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(engineId, "routing proxy awaitReady fail", notifyFailure)
            return false
        }
        return finishProxyOnly(engineId, chainResult.finalSocksPort, notifyFailure, bridge != null)
    }

    private suspend fun finishProxyOnly(
        engineId: EngineId,
        socksPort: Int,
        notifyFailure: Boolean,
        bridged: Boolean = false,
    ): Boolean {
        if (socksPort <= 0) {
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(engineId, "engine does not expose local proxy endpoint", notifyFailure)
            return false
        }
        if (!awaitEngineReady(engineId)) {
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(engineId, "proxy awaitReady fail", notifyFailure)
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
        if (bridged || engineId == EngineId.OPERA || engineId.manualStandaloneOnly || needsRoutedProbe(engineId)) {
            deps.engineWatchdog.startRoutedProbeWatchdog(engineId, if (bridged) EngineId.SINGBOX else engineId)
        }
        deps.statsLogger.start()
        return true
    }

    private fun needsRoutedProbe(engineId: EngineId): Boolean =
        deps.enginePlugins.firstOrNull { it.id == engineId }?.capabilities?.requiresRoutedProbe == true

    suspend fun engineNeedsCustomTun(engineId: EngineId): Boolean {
        val plugin = deps.enginePlugins.firstOrNull { it.id == engineId } ?: return false
        return plugin is TunFdAcceptor
    }

    private suspend fun establishTunAndChain(
        activeEngineId: EngineId,
        activeConfig: EngineConfig,
        splitConfig: SplitTunnelConfig,
        ipv6Enabled: Boolean,
        customDns: List<String>,
        usesCustomTun: Boolean,
        bridge: EngineConfig.Singbox?,
        notifyFailure: Boolean = true,
    ): Pair<ParcelFileDescriptor, ChainResult.Success>? {
        if (usesCustomTun) {
            val tun = establishTunForEngine(activeEngineId, splitConfig, ipv6Enabled) ?: return null
            state.lockdownStartupFdRef.getAndSet(null)?.runCatching { close() }
            if (state.stopping.get()) {
                runCatching { tun.close() }
                state.tunFdRef.compareAndSet(tun, null)
                return null
            }
            val chain = startChain(activeEngineId, activeConfig, notifyFailure) ?: return null
            return tun to chain
        }
        val chain = startChain(activeEngineId, activeConfig, notifyFailure, bridge) ?: return null
        val tun = establishTun(splitConfig, ipv6 = ipv6Enabled, customDns = customDns) ?: run {
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(
                activeEngineId,
                "establishTun fail after startChain",
                notifyFailure,
            )
            return null
        }
        state.lockdownStartupFdRef.getAndSet(null)?.runCatching { close() }
        if (state.stopping.get()) {
            runCatching { tun.close() }
            state.tunFdRef.compareAndSet(tun, null)
            runCatching { deps.chainOrchestrator.stop() }
            return null
        }
        return tun to chain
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
        if (needsBridge && (
                engineId.manualStandaloneOnly ||
                    !plugin.capabilities.providesLocalSocksWithoutUpstream ||
                    deps.enginePlugins.none { it.id == EngineId.SINGBOX }
            )
        ) return null
        return if (trafficMode == TrafficMode.PROXY || needsBridge) {
            plugin.buildProxyConfigAwaitingStorage(settings)
        } else {
            plugin.buildManualConfigAwaitingStorage(settings)
        }
    }

    private fun policyBridgeConfig(engineId: EngineId, settings: SettingsModel): EngineConfig.Singbox? {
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

    private fun resolveTargetForUi(manualEngine: EngineId?, settings: SettingsModel): EngineId? {
        if (manualEngine != null) return manualEngine
        val pluginIds = deps.enginePlugins.filterNot { it.id.manualStandaloneOnly }.mapTo(mutableSetOf()) { it.id }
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
            if (id.manualStandaloneOnly) continue
            if (!engineAllowedForTrafficMode(id, trafficMode)) continue
            val config = buildEngineConfig(id, settings, trafficMode) ?: continue
            candidates += id to config
        }
        return candidates
    }

    private suspend fun autoCandidatesWithPreflight(
        settings: SettingsModel,
        trafficMode: TrafficMode,
        skipIds: Set<EngineId> = emptySet(),
    ): List<Pair<EngineId, EngineConfig>> {
        val candidates = autoCandidates(settings, trafficMode).filterNot { it.first in skipIds }
        if (candidates.isEmpty()) return emptyList()
        val accepted = mutableListOf<Pair<EngineId, EngineConfig>>()
        val protector = SocketProtector { _ -> true }
        for ((id, cfg) in candidates) {
            if (state.stopping.get()) return emptyList()
            val plugin = deps.enginePlugins.first { it.id == id }
            val preflight = plugin.preflight()
            if (preflight == null) {
                Log.i(TAG, "auto-mode preflight skip (null) engine=$id")
                accepted += id to cfg
                continue
            }
            deps.tunnelController.onProbing(id)
            val result = withTimeoutOrNull(PREFLIGHT_HARD_TIMEOUT_MS) {
                runCatching { preflight.probe(protector) }
                    .getOrElse {
                        if (it is CancellationException) throw it
                        EnginePreflight.Result.Fail("preflight threw: ${it.message}")
                    }
            } ?: EnginePreflight.Result.Fail("preflight hard-timeout ${PREFLIGHT_HARD_TIMEOUT_MS}ms")
            when (result) {
                is EnginePreflight.Result.Ok -> {
                    Log.i(TAG, "auto-mode preflight OK engine=$id")
                    accepted += id to cfg
                }
                is EnginePreflight.Result.Fail -> {
                    PersistentLoggers.warn(TAG, "auto-mode preflight FAIL engine=$id reason=${result.reason}")
                }
            }
        }
        return accepted
    }

    private fun engineAllowedForTrafficMode(engineId: EngineId, trafficMode: TrafficMode): Boolean {
        if (trafficMode == TrafficMode.TUN) return true
        return deps.enginePlugins.firstOrNull { it.id == engineId }
            ?.capabilities
            ?.providesLocalSocksWithoutUpstream == true
    }

    private suspend fun establishTunForEngine(
        engineId: EngineId,
        splitConfig: SplitTunnelConfig,
        ipv6Enabled: Boolean,
    ): ParcelFileDescriptor? {
        val plugin = deps.enginePlugins.first { it.id == engineId }
        val spec = plugin.tunSpec() ?: return null
        val routedSpec = spec.forSplitMode(splitConfig.mode)
        val builder = deps.tunBuilderHelper.applyEngineTunSpec(routedSpec, ipv6Enabled)
        TunBuilderConfigurator(packageName).apply(builder, splitConfig, excludeSelf = true)
        PersistentLoggers.debug(
            TAG,
            "engineTUN params: engine=$engineId mode=${splitConfig.mode} " +
                "blocklist=${splitConfig.blocklist.size} " +
                "allowlist=${splitConfig.allowlist.size} " +
                "allowFamilyV4=${spec.allowFamilyV4} allowFamilyV6=${spec.allowFamilyV6} " +
                "routeAllV4=${spec.routeAllV4} routeAllV6=${spec.routeAllV6} " +
                "dns=${spec.dnsServers.size} ipv6Enabled=$ipv6Enabled",
        )
        val before = TunInterfaceStats.snapshotTunInterfaces()
        val pfd = try {
            builder.establish()
        } catch (t: Throwable) {
            PersistentLoggers.error(TAG, "engine TUN establish threw: ${t.message}")
            if (!deps.engineWatchdog.handleEngineFailure(engineId, "VPN slot занят — выключите другой VPN")) {
                stopVpnRequest()
            }
            return null
        }
        if (pfd == null) {
            PersistentLoggers.error(
                TAG,
                "engine TUN establish returned null — VPN slot занят другим приложением",
            )
            if (!deps.engineWatchdog.handleEngineFailure(engineId, "VPN slot занят — выключите другой VPN")) {
                stopVpnRequest()
            }
            return null
        }
        val previousFd = state.tunFdRef.getAndSet(pfd)
        captureTunIfaceName(before)
        runCatching { previousFd?.close() }
        val iface = state.tunIfaceNameRef.get()
        Log.i(TAG, "engine TUN established fd=${pfd.fd} engineId=$engineId mtu=${spec.mtu} iface=$iface")
        return pfd
    }

    private fun captureTunIfaceName(before: Set<String>) {
        val after = TunInterfaceStats.snapshotTunInterfaces()
        val picked = TunInterfaceStats.pickNewTunInterface(before, after)
        state.tunIfaceNameRef.set(picked)
        if (picked == null) {
            Log.d(TAG, "tun interface discovery failed — stats logger будет получать null")
        }
    }

    private fun establishTun(
        splitConfig: SplitTunnelConfig,
        ipv6: Boolean,
        customDns: List<String>,
    ): ParcelFileDescriptor? {
        val before = TunInterfaceStats.snapshotTunInterfaces()
        val fd = try {
            deps.tunBuilderHelper.buildTunBuilder(
                splitConfig = splitConfig,
                ipv6Enabled = ipv6,
                customDnsServers = customDns,
            ).establish()
        } catch (t: Throwable) {
            PersistentLoggers.error(TAG, "establish threw: ${t.message}")
            stopVpnRequest()
            return null
        }
        if (fd == null) {
            PersistentLoggers.error(
                TAG,
                "establish returned null — VPN slot занят другим приложением (другой VPN active)",
            )
            stopVpnRequest()
            return null
        }
        val previousFd = state.tunFdRef.getAndSet(fd)
        captureTunIfaceName(before)
        runCatching { previousFd?.close() }
        Log.i(TAG, "TUN established fd=${fd.fd} iface=${state.tunIfaceNameRef.get()}")
        return fd
    }

    private suspend fun startChain(
        engineId: EngineId,
        config: EngineConfig,
        notifyFailure: Boolean = true,
        bridge: EngineConfig.Singbox? = null,
    ): ChainResult.Success? {
        val timeoutMs = chainStartTimeoutMs(engineId) + if (bridge != null) BRIDGE_START_TIMEOUT_MS else 0L
        val chainResult = withTimeoutOrNull(timeoutMs) {
            try {
                val steps = buildList {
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

    private suspend fun routeTrafficForEngine(
        engineId: EngineId,
        fd: ParcelFileDescriptor,
        socksPort: Int,
        notifyFailure: Boolean = true,
        preserveTunOnFailure: Boolean = false,
        routingEngineId: EngineId = engineId,
    ): Boolean {
        val engine = deps.enginePlugins.firstOrNull { it.id == routingEngineId }
        if (engine is TunFdAcceptor) {
            val rawDupFd = fd.dup().detachFd()
            val result = try {
                engine.attachTun(rawDupFd)
            } catch (t: Throwable) {
                runCatching { ParcelFileDescriptor.adoptFd(rawDupFd).close() }
                if (!preserveTunOnFailure) runCatching { state.tunFdRef.getAndSet(null)?.close() }
                PersistentLoggers.error(TAG, "attachTun threw: ${t.message}")
                runCatching { deps.chainOrchestrator.stop() }
                reportEngineFailure(engineId, "attachTun threw: ${t.message}", notifyFailure)
                return false
            }
            return when (result) {
                TunAttachResult.Success -> {
                    if (state.stopping.get()) {
                        runCatching { deps.chainOrchestrator.stop() }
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
                    runCatching { deps.chainOrchestrator.stop() }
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
        val code = try {
            deps.tunnelGateway.start(
                HevTunnelConfig(tunPfd = fd, socksAddress = "127.0.0.1", socksPort = socksPort),
            )
        } catch (t: Throwable) {
            PersistentLoggers.error(TAG, "tunnelGateway.start threw: ${t.message}")
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(engineId, "tunnel threw: ${t.message}", notifyFailure)
            return false
        }
        if (code != 0) {
            PersistentLoggers.error(TAG, "tunnel start failed code=$code")
            runCatching { deps.chainOrchestrator.stop() }
            reportEngineFailure(engineId, "tunnel code=$code", notifyFailure)
            return false
        }
        return true
    }

    private fun reportEngineFailure(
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

    private suspend fun resetAfterAutoCandidateFailure(
        engineId: EngineId,
        preserveTunOnFailure: Boolean,
    ) {
        PersistentLoggers.warn(TAG, "auto-mode: retry next candidate after $engineId failure")
        if (!preserveTunOnFailure) runCatching { state.tunFdRef.getAndSet(null)?.close() }
        runCatching { deps.chainOrchestrator.stop() }
        val state = deps.tunnelController.state.value
        if (state is TunnelState.Connected || state is TunnelState.Connecting || state is TunnelState.Probing) {
            deps.tunnelController.onDisconnecting()
        }
        deps.tunnelController.reset()
    }

    companion object {
        private const val TAG = "StartSequenceCoordinator"
        const val SETTINGS_READ_TIMEOUT_MS = 1_500L
        const val CHAIN_START_TIMEOUT_MS = EngineStartupBudget.DEFAULT_CHAIN_TIMEOUT_MS
        const val PREFLIGHT_HARD_TIMEOUT_MS = 7_000L
        private const val BRIDGE_START_TIMEOUT_MS = 60_000L

        internal fun chainStartTimeoutMs(engineId: EngineId): Long = EngineStartupBudget.chainTimeoutMs(engineId)
    }
}
