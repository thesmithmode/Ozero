package ru.ozero.enginesingbox

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import java.io.File
import java.util.UUID
import javax.inject.Inject

@Suppress("TooManyFunctions", "LargeClass")
class SingboxEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    @SingboxPrefs dataStore: DataStore<Preferences>,
    profileDao: ProxyProfileDao,
    proxyChainDao: ProxyChainDao,
    private val routingAdapter: SingboxRoutingAdapter? = null,
    private val endpointBinary: File? = null,
    private val onProcessDied: () -> Unit = {},
    candidateMemory: SingboxCandidateMemory?,
) : EnginePlugin, TunFdAcceptor {

    constructor(
        context: Context,
        dataStore: DataStore<Preferences>,
        profileDao: ProxyProfileDao,
        proxyChainDao: ProxyChainDao,
        routingAdapter: SingboxRoutingAdapter? = null,
        endpointBinary: File? = null,
        onProcessDied: () -> Unit = {},
    ) : this(context, dataStore, profileDao, proxyChainDao, routingAdapter, endpointBinary, onProcessDied, null)

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val profileStore = SingboxProfileStore(dataStore, profileDao, proxyChainDao, candidateMemory)

    private val state = SingboxRuntimeState()
    private var manualSession by state::manualSession
    internal var manualSessionFactory: (ManualProfileBean, EngineConfig.Singbox) -> ManualProfileSession =
        { bean, config -> manualProfileSession(context, endpointBinary, bean, config) }

    internal var routedProbe: SingboxRoutedProbe = SingboxHttp204RoutedProbe(diagnostic = ::logAndroidRoutedProbe)

    private var runtimeIpv6Enabled by state::runtimeIpv6Enabled

    override val id = EngineId.SINGBOX

    override val capabilities = EngineCapabilities(
        supportsTcp = true,
        supportsUdp = true,
        supportsDoH = false,
        localOnly = false,
        requiresServer = true,
        supportsUpstreamSocks = true,
        providesLocalSocks = true,
        providesLocalSocksWithoutUpstream = true,
    )

    private var proxy by state::proxy
    private var pendingConfig by state::pendingConfig
    private var pendingSocksPort by state::pendingSocksPort
    private var chainMode by state::chainMode
    private var pendingTunAutoSelect by state::pendingTunAutoSelect
    private var activeTunAutoSelect by state::activeTunAutoSelect
    private var activeSocksPort by state::activeSocksPort
    private var activeAutoSelect by state::activeAutoSelect
    private val bindLock = state.bindLock
    private val lifecycleMutex = state.lifecycleMutex
    private val lifecycleGeneration = state.lifecycleGeneration
    private val binding = SingboxServiceBinding(
        context, engineScope, state, ::releaseDisconnectedSession, onProcessDied,
    )
    private val health = SingboxEngineHealth(state, { routedProbe }, state::clearRuntimeState) { operation, failure ->
        binding.logIpcFailure(operation, failure)
    }

    private var runtimeOwnerId by state::runtimeOwnerId
    private var pendingRuntimeOwnerId by state::pendingRuntimeOwnerId
    private var activeProfileId by state::activeProfileId

    private val localProtector = SingboxSocketProtector()

    override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
        require(config is EngineConfig.Singbox) { "SingboxEngine requires EngineConfig.Singbox" }
        return lifecycleMutex.withLock {
            if (unconfirmedStopProxy != null || manualSession != null) {
                return@withLock StartResult.Failure("previous sing-box runtime has not stopped")
            }
            val generation = lifecycleGeneration.incrementAndGet()
            activeProfileId = config.profileId

            chainMode = upstream !is Upstream.None || config.proxyMode
            PersistentLoggers.debug(
                TAG,
                "start generation=$generation proxyMode=${config.proxyMode} upstream=${upstream::class.simpleName} " +
                    "protocolType=${config.protocolType} autoCount=${config.autoSelectBeanBlobs.size} " +
                    "chainCount=${config.chainBeanBlobs.size} " +
                    "hasWireGuard=${config.wireGuardConfig != null} beanBytes=${config.beanBlob.size}",
            )
            if (isManualProtocol(config.protocolType)) {
                return@withLock startManualProfile(config, upstream, generation)
            }
            if (config.localSocksBridge) {
                val socks = upstream as? Upstream.Socks5
                    ?: return@withLock StartResult.Failure("local SOCKS bridge requires an upstream")
                if (socks.host != "127.0.0.1" || socks.port !in 1..65535 || config.routingConfigJson == null) {
                    return@withLock StartResult.Failure("invalid local SOCKS bridge")
                }
                return@withLock startLocalSocksBridge(config, socks, generation)
            }
            if (config.proxyMode && upstream is Upstream.None) {
                return@withLock startProxyMode(config, upstream = null)
            }
            if (chainMode) {
                return@withLock when (upstream) {
                    is Upstream.Socks5 -> startChainMode(config, upstream)
                    else -> StartResult.Failure("SingboxEngine chain requires Socks5, got $upstream")
                }
            }

            activeSocksPort = 0
            activeAutoSelect = config.autoSelectBeanBlobs.isNotEmpty()
            pendingSocksPort = 0
            pendingConfig = null
            val probePort = allocateChainPort()
            val rawJson = when (val result = buildPendingConfig(config, probePort)) {
                is BuildConfigResult.Success -> result.json
                is BuildConfigResult.Failure -> {
                    activeAutoSelect = false
                    PersistentLoggers.warn(
                        TAG,
                        "singbox config rejected profileId=${config.profileId ?: "unknown"} " +
                            "category=${result.category} reason=${result.reason ?: "none"} " +
                            "exceptionClass=${result.exceptionClass ?: "none"} " +
                            "inputs=${result.inputFailures.failureCounts()}",
                    )
                    return@withLock StartResult.Failure(result.stableReason())
                }
            }
            val json = routingAdapter.applyPolicy(rawJson, config) ?: run {
                state.clearRuntimeState()
                return@withLock StartResult.Failure("routing policy unavailable")
            }
            PersistentLoggers.debug(
                TAG,
                "config built profileId=${config.profileId ?: "unknown"} " +
                    "autoSelect=${config.autoSelectBeanBlobs.isNotEmpty()} probePort=$probePort " +
                    "fingerprint=${json.singboxConfigFingerprint()} len=${json.length}",
            )

            binding.bindOrFail()?.let {
                state.clearRuntimeState()
                return@withLock it
            }

            pendingConfig = json
            pendingSocksPort = probePort
            pendingTunAutoSelect = config.autoSelectBeanBlobs.isNotEmpty()
            pendingRuntimeOwnerId = newRuntimeOwnerId()
            StartResult.Success(socksPort = 0)
        }
    }

    private suspend fun startManualProfile(
        config: EngineConfig.Singbox,
        upstream: Upstream,
        generation: Long,
    ): StartResult {
        var started = false
        return try {
            val bean = config.manualProfile(upstream) ?: return StartResult.Failure("invalid manual profile")
            state.clearRuntimeState()
            activeProfileId = config.profileId
            runtimeIpv6Enabled = config.ipv6Enabled
            val session = manualSessionFactory(bean, config)
            manualSession = session
            val port = allocateChainPort()
            val json = session.start(port)
            currentCoroutineContext().ensureActive()
            check(session.isReady() && state.isCurrentLifecycle(generation))
            val result = startBridgeRuntime(config, generation, port, json)
            if (result is StartResult.Success) {
                currentCoroutineContext().ensureActive()
                watchManualSession(session, generation, port)
                started = true
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            StartResult.Failure("manual profile startup failed")
        } finally {
            if (!started && manualSession != null) {
                withContext(NonCancellable) {
                    if (activeSocksPort != 0 || pendingConfig != null) stopLocked() else stopManualSession()
                }
            }
        }
    }

    private fun watchManualSession(session: ManualProfileSession, generation: Long, port: Int) {
        engineScope.launch {
            var healthy = true
            while (healthy && manualSession === session && state.isCurrentLifecycle(generation)) {
                healthy = monitorManualSession(session, generation, port)
            }
        }
    }

    private suspend fun monitorManualSession(session: ManualProfileSession, generation: Long, port: Int): Boolean {
        delay(STATS_POLL_MS)
        if (manualSession !== session || !state.isCurrentLifecycle(generation)) return false
        val healthy = try {
            session.monitor(port)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (healthy) return true
        lifecycleMutex.withLock {
            if (manualSession === session && state.isCurrentLifecycle(generation)) {
                stopLocked()
                runCatching { onProcessDied() }
            }
        }
        return false
    }

    private suspend fun stopManualSession() {
        val session = manualSession ?: return
        withContext(NonCancellable) {
            if (runCatching { session.stop() }.isSuccess) {
                manualSession = null
                retryStopConfirmed = unconfirmedStopProxy == null
            } else {
                retryStopConfirmed = false
                PersistentLoggers.warn(TAG, "manual profile stop not confirmed")
            }
        }
    }

    private fun releaseDisconnectedSession() {
        val session = manualSession ?: return
        engineScope.launch {
            lifecycleMutex.withLock {
                if (manualSession === session) stopManualSession()
            }
        }
    }

    private suspend fun startLocalSocksBridge(
        config: EngineConfig.Singbox,
        socks: Upstream.Socks5,
        generation: Long,
    ): StartResult {
        chainMode = config.proxyMode
        runtimeIpv6Enabled = config.ipv6Enabled
        state.clearRuntimeState()
        activeSocksPort = 0
        activeAutoSelect = false
        activeTunAutoSelect = false
        val port = allocateChainPort()
        if (port == socks.port) return StartResult.Failure("local SOCKS bridge port collision")
        val raw = ConfigBuilder.buildLocalSocksBridgeConfig(
            socksPort = socks.port,
            listenPort = port.takeIf { config.proxyMode },
            probeSocksPort = port.takeUnless { config.proxyMode },
            dnsServers = config.dnsServers,
            ipv6Enabled = config.ipv6Enabled,
        )
        val json = routingAdapter.applyPolicy(raw, config, proxyMode = config.proxyMode)
            ?: return StartResult.Failure("routing policy unavailable")
        return startBridgeRuntime(config, generation, port, json)
    }

    private fun startBridgeRuntime(
        config: EngineConfig.Singbox,
        generation: Long,
        port: Int,
        json: String,
    ): StartResult {
        binding.bindOrFail()?.let { return it }
        if (config.proxyMode) return startProxyRuntime(json, generation, port, proxyAutoSelect = false)
        pendingConfig = json
        pendingSocksPort = port
        pendingTunAutoSelect = false
        pendingRuntimeOwnerId = newRuntimeOwnerId()
        return StartResult.Success(socksPort = if (config.localSocksBridge) port else 0)
    }

    private suspend fun startChainMode(config: EngineConfig.Singbox, upstream: Upstream.Socks5): StartResult {
        val configUpstream = ConfigBuilder.Upstream(upstream.host, upstream.port)
        return startProxyMode(config, configUpstream)
    }

    @Suppress("ReturnCount")
    private suspend fun startProxyMode(
        config: EngineConfig.Singbox,
        upstream: ConfigBuilder.Upstream?,
    ): StartResult {
        if (upstream != null && config.routingConfigJson != null) {
            return StartResult.Failure("routing policy unavailable for chained upstream")
        }
        val generation = lifecycleGeneration.get()
        activeSocksPort = 0
        activeAutoSelect = false
        activeTunAutoSelect = false
        pendingSocksPort = 0
        pendingConfig = null
        val port = allocateChainPort()
        val proxyAutoSelect = config.autoSelectBeanBlobs.isNotEmpty()
        val rawJson = when (val result = buildProxyRuntimeConfig(config, port, upstream)) {
            is ProxyConfigResult.Success -> result.json
            is ProxyConfigResult.Failure -> return StartResult.Failure(result.reason)
        }
        val json = routingAdapter.applyPolicy(rawJson, config, proxyMode = true)
            ?: return StartResult.Failure("routing policy unavailable")
        PersistentLoggers.debug(
            TAG,
            "startProxyMode config built port=$port upstream=${upstream != null} " +
                "fingerprint=${json.singboxConfigFingerprint()} len=${json.length}",
        )

        binding.bindOrFail()?.let {
            activeSocksPort = 0
            return it
        }

        return startProxyRuntime(json, generation, port, proxyAutoSelect)
    }

    private fun startProxyRuntime(
        json: String,
        generation: Long,
        port: Int,
        proxyAutoSelect: Boolean,
    ): StartResult {
        val p = proxy ?: return StartResult.Failure("SingboxEngineService not connected for chain mode")
        val attemptedOwnerId = newRuntimeOwnerId()
        var runtimeStartAttempted = false
        return runCatching {
            runtimeStartAttempted = true
            p.startProxyMode(attemptedOwnerId, json, localProtector)
            runtimeOwnerId = attemptedOwnerId
            val runtimeRunning = runCatching { p.runtimeRunning() }
                .onFailure { binding.logIpcFailure("startProxyMode.runtimeRunning", it) }
                .getOrDefault(false)
            PersistentLoggers.debug(
                TAG,
                "startProxyMode AIDL returned port=$port runtimeRunning=$runtimeRunning",
            )
            if (!runtimeRunning) {
                activeSocksPort = 0
                stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                return StartResult.Failure("sing-box proxy runtime failed to start")
            }
            val published = synchronized(bindLock) {
                if (!state.isCurrentLifecycle(generation) || proxy !== p || runtimeOwnerId != attemptedOwnerId) {
                    false
                } else {
                    activeAutoSelect = proxyAutoSelect
                    activeSocksPort = port
                    true
                }
            }
            if (!published) {
                stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                return StartResult.Failure("stale sing-box proxy start")
            }
            PersistentLoggers.info(TAG, "startProxyMode sent over AIDL port=$port")
            StartResult.Success(socksPort = port)
        }.getOrElse {
            activeSocksPort = 0
            if (runtimeStartAttempted) stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
            if (it is CancellationException) throw it
            PersistentLoggers.error(
                TAG,
                "startProxyMode failed exceptionClass=${it::class.java.simpleName} stableCategory=aidl",
            )
            StartResult.Failure("AIDL failed")
        }
    }

    override suspend fun attachTun(tunFd: Int): TunAttachResult = lifecycleMutex.withLock {
        val pendingManual = manualSession != null && pendingConfig != null && !chainMode
        try {
            attachTunLocked(tunFd)
        } finally {
            if (pendingManual && activeSocksPort == 0) {
                state.clearRuntimeState()
                stopManualSession()
            }
        }
    }

    private suspend fun attachTunLocked(tunFd: Int): TunAttachResult {
        return run attach@{
            if (chainMode) return@attach TunAttachResult.Failure("chain mode - TUN not used")
            val json = pendingConfig ?: return@attach TunAttachResult.Failure("attachTun called before start()")
            val p = proxy ?: run {
                state.clearRuntimeState()
                return@attach TunAttachResult.Failure("SingboxEngineService not connected")
            }
            val generation = lifecycleGeneration.get()
            val attemptedOwnerId = pendingRuntimeOwnerId
            val transportPfd = ParcelFileDescriptor.fromFd(tunFd)
            var runtimeStartAttempted = false
            val result = try {
                runCatching {
                    PersistentLoggers.debug(
                        TAG,
                        "attachTun start generation=$generation rawFd=$tunFd pendingPort=$pendingSocksPort " +
                            "fingerprint=${json.singboxConfigFingerprint()} len=${json.length}",
                    )
                    runtimeStartAttempted = true
                    p.startWithConfig(attemptedOwnerId, transportPfd, json, localProtector)
                    runtimeOwnerId = attemptedOwnerId
                    delay(150)
                    val runtimeRunning = runCatching { p.runtimeRunning() }
                        .onFailure { binding.logIpcFailure("attachTun.runtimeRunning", it) }
                        .getOrDefault(false)
                    if (!state.isCurrentLifecycle(generation)) {
                        stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                        state.clearRuntimeState()
                        return@runCatching TunAttachResult.Failure("stale sing-box attach")
                    }
                    PersistentLoggers.debug(
                        TAG,
                        "attachTun AIDL returned generation=$generation rawFd=$tunFd pendingPort=$pendingSocksPort " +
                            "runtimeRunning=$runtimeRunning",
                    )
                    if (!runtimeRunning) {
                        stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                        state.clearRuntimeState()
                        return@runCatching TunAttachResult.Failure("sing-box runtime failed to start")
                    }
                    val published = synchronized(bindLock) {
                        if (!state.isCurrentLifecycle(generation) || proxy !== p) {
                            false
                        } else {
                            activeSocksPort = pendingSocksPort
                            activeTunAutoSelect = pendingTunAutoSelect
                            pendingTunAutoSelect = false
                            pendingSocksPort = 0
                            pendingConfig = null
                            pendingRuntimeOwnerId = 0
                            true
                        }
                    }
                    if (!published) {
                        stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                        state.clearRuntimeState()
                        return@runCatching TunAttachResult.Failure("stale sing-box attach")
                    }
                    PersistentLoggers.debug(
                        TAG,
                        "runtime connected profileId=${activeProfileId ?: "unknown"} generation=$generation " +
                            "activePort=$activeSocksPort autoSelect=$activeTunAutoSelect",
                    )
                    TunAttachResult.Success
                }.getOrElse {
                    if (runtimeStartAttempted) stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                    state.clearRuntimeState()
                    if (it is CancellationException) throw it
                    binding.logIpcFailure("attachTun.startWithConfig", it, generation)
                    TunAttachResult.Failure("AIDL failed (${it.safeFailureReason()})")
                }
            } finally {
                runCatching { transportPfd.close() }
            }
            if (result == TunAttachResult.Success) closeAttachedTun(tunFd)
            return@attach result
        }
    }

    private fun stopRuntimeAfterFailedReadiness(p: ISingboxEngineProcess, ownerId: Long = runtimeOwnerId) {
        val stopped = runCatching {
            val stopped = p.stopAndWait(ownerId, REMOTE_STOP_TIMEOUT_MS)
            if (!stopped) PersistentLoggers.warn(TAG, "stop after routed probe failure timed out")
            stopped
        }.onFailure { logConfigException("stop after routed probe failure", it) }.getOrDefault(false)
        if (!stopped && manualSession != null) {
            runtimeOwnerId = ownerId
            unconfirmedStopProxy = p
            retryStopConfirmed = false
        }
    }

    private fun newRuntimeOwnerId(): Long = UUID.randomUUID().mostSignificantBits

    override suspend fun stop() {
        lifecycleMutex.withLock { stopLocked() }
    }

    private suspend fun stopLocked() {
        lifecycleGeneration.incrementAndGet()
        pendingConfig = null
        pendingTunAutoSelect = false
        pendingSocksPort = 0
        pendingRuntimeOwnerId = 0
        chainMode = false
        activeAutoSelect = false
        activeTunAutoSelect = false
        activeSocksPort = 0
        val p = unconfirmedStopProxy ?: proxy
        if (p != null) {
            val stopped = runCatching {
                val stopped = p.stopAndWait(runtimeOwnerId, REMOTE_STOP_TIMEOUT_MS)
                if (!stopped) PersistentLoggers.warn(TAG, "proxy.stopAndWait() timed out")
                stopped
            }.onFailure { logConfigException("proxy stop", it) }.getOrDefault(false)
            retryStopConfirmed = stopped
            unconfirmedStopProxy = if (stopped) null else p
        }
        try {
            binding.close()
        } finally {
            stopManualSession()
        }
    }

    private var unconfirmedStopProxy by state::unconfirmedStopProxy
    private var retryStopConfirmed by state::retryStopConfirmed

    override fun isStoppedForRetry(): Boolean = retryStopConfirmed

    override fun stopTimeoutMs(): Long = ENGINE_STOP_TIMEOUT_MS

    override suspend fun probe(): ProbeResult = health.probe()

    override suspend fun awaitReady(): EnginePlugin.ReadyResult = health.awaitReady()

    override fun stats(): Flow<EngineStats> = singboxRuntimeStats(
        process = { proxy },
        onFailure = { binding.logIpcFailure("stats.getStats", it) },
        pollIntervalMs = STATS_POLL_MS,
    )

    override suspend fun tunSpec(): TunSpec = singboxTunSpec { runtimeIpv6Enabled }

    override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy = health.exitNodeStrategy()

    override fun buildManualConfig(settings: SettingsModel?): EngineConfig? = runBlocking(Dispatchers.IO) {
        buildManualConfigAwaitingStorage(settings)
    }

    override suspend fun buildManualConfigAwaitingStorage(settings: SettingsModel?): EngineConfig? {
        val snapshot = profileStore.loadStorageSnapshot(settings?.ipv6Enabled ?: false) ?: return null
        runtimeIpv6Enabled = settings?.ipv6Enabled ?: false
        return snapshot.buildManualConfig(settings)
    }

    override fun buildProxyConfig(settings: SettingsModel?): EngineConfig? =
        buildManualConfig(settings)?.let { it as? EngineConfig.Singbox }?.copy(proxyMode = true)

    override suspend fun buildProxyConfigAwaitingStorage(settings: SettingsModel?): EngineConfig? =
        buildManualConfigAwaitingStorage(settings)?.let { it as? EngineConfig.Singbox }?.copy(proxyMode = true)

    private fun allocateChainPort(): Int {
        val offset = chainPortCounter.getAndIncrement() % CHAIN_PORT_RANGE
        return CHAIN_PORT_BASE + offset
    }

    companion object {
        private const val STATS_POLL_MS = 1_000L
        private const val REMOTE_STOP_TIMEOUT_MS = 3_000L
        private const val ENGINE_STOP_TIMEOUT_MS = 4_000L
        internal const val MAX_AUTO_PROFILE_SCAN = 2_000
        private const val CHAIN_PORT_BASE = 49408
        private const val CHAIN_PORT_RANGE = 256
        private val chainPortCounter = java.util.concurrent.atomic.AtomicInteger(0)
        val SINGBOX_DNS_SERVERS_KEY = stringSetPreferencesKey("singbox_dns_servers")
        const val SELECTED_AUTO = -1L
        const val PROTOCOL_AUTO_SELECT = -1
        const val PROTOCOL_VLESS = 0
        const val PROTOCOL_VMESS = 1
        const val PROTOCOL_TROJAN = 2
        const val PROTOCOL_SHADOWSOCKS = 3
    }
}

private fun closeAttachedTun(tunFd: Int) {
    runCatching { ParcelFileDescriptor.adoptFd(tunFd).close() }
        .onFailure { PersistentLoggers.warn(TAG, "attachTun raw fd close failed: ${it.message}") }
}

internal fun Throwable.safeExceptionClass(): String = this::class.simpleName ?: "Throwable"

private fun Throwable.safeFailureReason(): String {
    val exceptionClass = safeExceptionClass()
    val sanitizedMessage = LogSanitizer.sanitize(message.orEmpty()).take(256)
    return if (sanitizedMessage.isBlank()) exceptionClass else "$exceptionClass: $sanitizedMessage"
}

private const val TAG = "SingboxEngine"
