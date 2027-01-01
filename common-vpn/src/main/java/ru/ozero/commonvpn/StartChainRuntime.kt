package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.enginescore.ChainResult
import ru.ozero.enginescore.ChainStep
import ru.ozero.enginescore.EngineChains
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

internal class StartChainRuntime(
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
            state.elapsedAnchorRef,
        )
        if (record != null) withContext(NonCancellable) { record.writeWithRetry() }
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
                (
                    it.chainBeanBlobs.isNotEmpty() ||
                        it.chainProfileIds.isNotEmpty() ||
                        it.missingChainProfileIds.isNotEmpty()
                    )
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
