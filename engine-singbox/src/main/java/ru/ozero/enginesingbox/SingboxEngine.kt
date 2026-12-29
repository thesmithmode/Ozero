package ru.ozero.enginesingbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.app.ActivityManager
import android.os.Build
import android.os.IBinder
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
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
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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

    @Volatile private var manualSession: ManualProfileSession? = null
    internal var manualSessionFactory: (ManualProfileBean, EngineConfig.Singbox) -> ManualProfileSession =
        { bean, config -> manualProfileSession(context, endpointBinary, bean, config) }

    internal var routedProbe: SingboxRoutedProbe = SingboxHttp204RoutedProbe(diagnostic = ::logAndroidRoutedProbe)

    @Volatile
    private var runtimeIpv6Enabled: Boolean = false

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

    @Volatile
    private var proxy: ISingboxEngineProcess? = null

    @Volatile
    private var serviceConn: ServiceConnection? = null

    @Volatile
    private var engineBinder: IBinder? = null

    @Volatile
    private var deathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var engineProcessId: Int = -1

    @Volatile
    private var pendingConfig: String? = null

    @Volatile
    private var pendingSocksPort: Int = 0

    @Volatile
    private var chainMode: Boolean = false

    @Volatile
    private var pendingTunAutoSelect: Boolean = false

    @Volatile
    private var activeTunAutoSelect: Boolean = false

    @Volatile
    private var activeSocksPort: Int = 0

    @Volatile
    private var activeAutoSelect: Boolean = false

    private val bindLock = Any()
    private val lifecycleMutex = Mutex()
    private val lifecycleGeneration = AtomicLong(0)
    private val connectionGeneration = AtomicLong(0)
    private val localSocksReadiness = SingboxLocalSocksReadiness()

    @Volatile
    private var runtimeOwnerId: Long = 0

    @Volatile
    private var pendingRuntimeOwnerId: Long = 0

    @Volatile
    private var activeProfileId: Long? = null

    private val localProtector = object : ISingboxProtector.Stub() {
        override fun protect(socket: ParcelFileDescriptor): Boolean = socket.use {
            val result = VpnSocketProtectorHolder.protect(it.fd)
            if (!result) PersistentLoggers.warn(TAG, "operation=protect stableCategory=SOCKET_PROTECT_FAILED")
            result
        }
    }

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
                clearPendingStart()
                return@withLock StartResult.Failure("routing policy unavailable")
            }
            PersistentLoggers.debug(
                TAG,
                "config built profileId=${config.profileId ?: "unknown"} " +
                    "autoSelect=${config.autoSelectBeanBlobs.isNotEmpty()} probePort=$probePort " +
                    "fingerprint=${json.singboxConfigFingerprint()} len=${json.length}",
            )

            bindOrFail()?.let {
                clearPendingStart()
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
            clearRuntimeState()
            activeProfileId = config.profileId
            runtimeIpv6Enabled = config.ipv6Enabled
            val session = manualSessionFactory(bean, config)
            manualSession = session
            val port = allocateChainPort()
            val json = session.start(port)
            currentCoroutineContext().ensureActive()
            check(session.isReady() && isCurrentLifecycle(generation))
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
            while (healthy && manualSession === session && isCurrentLifecycle(generation)) {
                healthy = monitorManualSession(session, generation, port)
            }
        }
    }

    private suspend fun monitorManualSession(session: ManualProfileSession, generation: Long, port: Int): Boolean {
        delay(STATS_POLL_MS)
        if (manualSession !== session || !isCurrentLifecycle(generation)) return false
        val healthy = try {
            session.monitor(port)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (healthy) return true
        lifecycleMutex.withLock {
            if (manualSession === session && isCurrentLifecycle(generation)) {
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
        clearPendingStart()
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
        bindOrFail()?.let { return it }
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

        bindOrFail()?.let {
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
                .onFailure { logIpcFailure("startProxyMode.runtimeRunning", it) }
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
                if (!isCurrentLifecycle(generation) || proxy !== p || runtimeOwnerId != attemptedOwnerId) {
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
                clearPendingStart()
                stopManualSession()
            }
        }
    }

    private suspend fun attachTunLocked(tunFd: Int): TunAttachResult {
        return run attach@{
            if (chainMode) return@attach TunAttachResult.Failure("chain mode - TUN not used")
            val json = pendingConfig ?: return@attach TunAttachResult.Failure("attachTun called before start()")
            val p = proxy ?: run {
                clearPendingStart()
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
                        .onFailure { logIpcFailure("attachTun.runtimeRunning", it) }
                        .getOrDefault(false)
                    if (!isCurrentLifecycle(generation)) {
                        stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                        clearPendingStart()
                        return@runCatching TunAttachResult.Failure("stale sing-box attach")
                    }
                    PersistentLoggers.debug(
                        TAG,
                        "attachTun AIDL returned generation=$generation rawFd=$tunFd pendingPort=$pendingSocksPort " +
                            "runtimeRunning=$runtimeRunning",
                    )
                    if (!runtimeRunning) {
                        stopRuntimeAfterFailedReadiness(p, attemptedOwnerId)
                        clearPendingStart()
                        return@runCatching TunAttachResult.Failure("sing-box runtime failed to start")
                    }
                    val published = synchronized(bindLock) {
                        if (!isCurrentLifecycle(generation) || proxy !== p) {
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
                        clearPendingStart()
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
                    clearPendingStart()
                    if (it is CancellationException) throw it
                    logIpcFailure("attachTun.startWithConfig", it, generation)
                    TunAttachResult.Failure("AIDL failed (${it.safeFailureReason()})")
                }
            } finally {
                runCatching { transportPfd.close() }
            }
            if (result == TunAttachResult.Success) {
                runCatching { ParcelFileDescriptor.adoptFd(tunFd).close() }
                    .onFailure { PersistentLoggers.warn(TAG, "attachTun raw fd close failed: ${it.message}") }
            }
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
            close()
        } finally {
            stopManualSession()
        }
    }

    private var unconfirmedStopProxy: ISingboxEngineProcess? = null

    @Volatile private var retryStopConfirmed = true

    override fun isStoppedForRetry(): Boolean = retryStopConfirmed

    override fun stopTimeoutMs(): Long = ENGINE_STOP_TIMEOUT_MS

    override suspend fun probe(): ProbeResult {
        return probeInternal()
    }

    private suspend fun probeInternal(): ProbeResult {
        // A restart can reuse both the Binder and the port. Snapshot the generation while
        // start/stop are excluded, then release the mutex before IPC or socket operations.
        val generation: Long
        val p: ISingboxEngineProcess
        val port: Int
        lifecycleMutex.withLock {
            generation = lifecycleGeneration.get()
            p = proxy ?: return ProbeResult.Failure("sing-box process is not connected")
            port = activeSocksPort.takeIf { it > 0 }
                ?: return ProbeResult.Failure("sing-box SOCKS probe port is not active")
        }
        PersistentLoggers.debug(TAG, "probe start port=$port chainMode=$chainMode")
        val runtimeRunning = runCatching { p.runtimeRunning() }.getOrElse {
            logConfigException("runtime health check", it)
            return failLocalProbe(generation, "sing-box runtime health check failed")
        }
        if (!runtimeRunning) return failLocalProbe(generation, "sing-box runtime is not running")
        if (!isCurrentLifecycle(generation)) return ProbeResult.Failure("stale sing-box probe")
        if (!localSocksReadiness.handshake(port)) {
            return failLocalProbe(generation, "sing-box SOCKS5 listener is unavailable")
        }
        if (!isCurrentLifecycle(generation)) return ProbeResult.Failure("stale sing-box probe")
        return probeRoute(generation, port)
    }

    private suspend fun probeRoute(generation: Long, port: Int): ProbeResult {
        val session = manualSession
        if (!isCurrentLifecycle(generation)) return ProbeResult.Failure("stale sing-box probe")
        val result = if (session == null) {
            routedProbe.probe(port)
        } else {
            try {
                session.probe(port, routedProbe)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                RoutedProbeResult.Failure(RoutedProbeResult.Reason.IO)
            }
        }
        if (!isCurrentLifecycle(generation)) return ProbeResult.Failure("stale sing-box probe")
        return when (result) {
            is RoutedProbeResult.Success -> ProbeResult.Success(latencyMs = result.latencyMs)
            is RoutedProbeResult.Failure -> {
                PersistentLoggers.warn(
                    TAG,
                    "probe failed: reason=${result.reason} port=$port " +
                        "chainMode=$chainMode runtimeRunning=true",
                )
                ProbeResult.Failure(
                    result.reason.probeFailureMessage(),
                    code = ProbeResult.Failure.Code.ROUTED_PROBE_FAILED,
                )
            }
        }
    }

    private suspend fun failLocalProbe(generation: Long, reason: String): ProbeResult.Failure =
        lifecycleMutex.withLock {
            if (!isCurrentLifecycle(generation)) return@withLock ProbeResult.Failure("stale sing-box probe")
            clearRuntimeState()
            ProbeResult.Failure(reason)
        }

    override suspend fun awaitReady(): EnginePlugin.ReadyResult {
        val generation = lifecycleGeneration.get()
        val session = manualSession
        val process = proxy ?: return EnginePlugin.ReadyResult.Timeout("sing-box process is not connected").also {
            PersistentLoggers.warn(TAG, "readiness failed generation=$generation stage=process-not-connected")
        }
        val runtimeRunning = runCatching { process.runtimeRunning() }
            .onFailure { logIpcFailure("awaitReady.runtimeRunning", it) }
            .getOrDefault(false)
        if (!runtimeRunning) {
            PersistentLoggers.warn(TAG, "readiness failed generation=$generation stage=runtime-not-running")
            return EnginePlugin.ReadyResult.Timeout("sing-box runtime is not running")
        }
        val port = activeSocksPort
        if (!localSocksReadiness.awaitReady(port)) {
            PersistentLoggers.warn(TAG, "readiness failed generation=$generation stage=socks-not-ready port=$port")
            return EnginePlugin.ReadyResult.Timeout("sing-box SOCKS5 listener is not ready")
        }
        if (session != null && probeRoute(generation, port) !is ProbeResult.Success) {
            return EnginePlugin.ReadyResult.Timeout("manual profile route unavailable")
        }
        if (!isCurrentLifecycle(generation) || session !== manualSession || port != activeSocksPort) {
            return EnginePlugin.ReadyResult.Timeout("stale sing-box readiness")
        }
        return EnginePlugin.ReadyResult.Ready.also {
            PersistentLoggers.debug(
                TAG,
                "readiness passed generation=$generation port=$port",
            )
        }
    }

    override fun stats(): Flow<EngineStats> = flow {
        while (true) {
            val p = proxy
            if (p != null) {
                val s = runCatching { p.stats }
                    .onFailure { logIpcFailure("stats.getStats", it) }
                    .getOrNull()
                if (s?.available == true) {
                    emit(
                        EngineStats(
                            bytesIn = s.rxTotal,
                            bytesOut = s.txTotal,
                            activeConnections = s.activeConnections,
                        ),
                    )
                }
            }
            delay(STATS_POLL_MS)
        }
    }

    override suspend fun tunSpec(): TunSpec = TunSpec(
        sessionName = "Sing-box",
        mtu = 9000,
        blocking = false,
        ipv4Address = "172.19.0.1",
        ipv4PrefixLength = 30,
        dnsServers = buildList {
            add(TUN_DNS_V4)
            if (runtimeIpv6Enabled) add(TUN_DNS_V6)
        },
        allowFamilyV4 = true,
        allowFamilyV6 = runtimeIpv6Enabled,
        ipv6Address = "fdfe:dcba:9876::1".takeIf { runtimeIpv6Enabled },
        ipv6PrefixLength = 126,
        routeAllV4 = true,
        routeAllV6 = runtimeIpv6Enabled,
    )

    override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy {
        val port = activeSocksPort.takeIf { it > 0 }
        return if (port != null) {
            ExitNodeStrategy.ViaSocks("127.0.0.1", port)
        } else {
            ExitNodeStrategy.Unavailable("sing-box SOCKS probe unavailable")
        }
    }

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

    @Suppress("CognitiveComplexMethod")
    private fun bindOrFail(): StartResult.Failure? {
        val conn: ServiceConnection
        val connectionId: Long
        val latch = CountDownLatch(1)
        synchronized(bindLock) {
            if (proxy != null) return null
            connectionId = connectionGeneration.incrementAndGet()
            serviceConn?.let { unbindService(it, "replaceBinding") }
            unlinkDeath()
            conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (!isCurrentConnection(connectionId, this)) return
                    val connection = this
                    val process = ISingboxEngineProcess.Stub.asInterface(binder)
                    val connectedProcessId = runCatching { process?.processId() ?: -1 }.getOrElse {
                        logIpcFailure("processId", it, connectionId, -1)
                        -1
                    }
                    val recipient = IBinder.DeathRecipient {
                        synchronized(bindLock) {
                            if (!isCurrentConnection(connectionId, connection)) return@synchronized
                            proxy = null
                            engineBinder = null
                            lifecycleGeneration.incrementAndGet()
                            clearRuntimeState()
                            releaseDisconnectedSession()
                            logProcessExitInfo(connectedProcessId)
                            engineProcessId = -1
                            val ref = serviceConn
                            serviceConn = null
                            if (ref != null) unbindService(ref, "binderDeath", connectionId, connectedProcessId)
                            PersistentLoggers.warn(TAG, "SingboxEngineService binder died — :engine_singbox crash")
                            runCatching { onProcessDied() }.onFailure {
                                logIpcFailure("onProcessDied", it, connectionId, connectedProcessId)
                            }
                        }
                    }
                    synchronized(bindLock) {
                        if (!isCurrentConnection(connectionId, this)) return
                        proxy = process
                        engineBinder = binder
                        engineProcessId = connectedProcessId
                        deathRecipient = recipient
                        if (runCatching { binder.linkToDeath(recipient, 0) }.onFailure {
                                logIpcFailure("linkToDeath", it, connectionId, connectedProcessId)
                            }.isFailure
                        ) {
                            recipient.binderDied()
                            latch.countDown()
                            return
                        }
                        latch.countDown()
                    }
                    PersistentLoggers.debug(TAG, "SingboxEngineService connected")
                }

                override fun onNullBinding(name: ComponentName) {
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    synchronized(bindLock) {
                        if (!isCurrentConnection(connectionId, this)) return@synchronized
                        proxy = null
                        engineBinder = null
                        lifecycleGeneration.incrementAndGet()
                        clearRuntimeState()
                        releaseDisconnectedSession()
                        logProcessExitInfo(engineProcessId)
                        engineProcessId = -1
                        unlinkDeath()
                        val ref = serviceConn
                        serviceConn = null
                        if (ref != null) unbindService(ref, "serviceDisconnected", connectionId)
                        latch.countDown()
                        PersistentLoggers.warn(TAG, "SingboxEngineService disconnected — system unbind")
                        runCatching { onProcessDied() }.onFailure {
                            logIpcFailure("onProcessDied", it, connectionId)
                        }
                    }
                }

                override fun onBindingDied(name: ComponentName?) {
                    synchronized(bindLock) {
                        if (!isCurrentConnection(connectionId, this)) return@synchronized
                        proxy = null
                        engineBinder = null
                        lifecycleGeneration.incrementAndGet()
                        clearRuntimeState()
                        releaseDisconnectedSession()
                        logProcessExitInfo(engineProcessId)
                        engineProcessId = -1
                        unlinkDeath()
                        val ref = serviceConn
                        serviceConn = null
                        if (ref != null) unbindService(ref, "bindingDied", connectionId)
                        latch.countDown()
                        PersistentLoggers.warn(TAG, "SingboxEngineService binding died")
                        runCatching { onProcessDied() }.onFailure {
                            logIpcFailure("onProcessDied", it, connectionId)
                        }
                    }
                }
            }
            serviceConn = conn
            val component = ComponentName(context, "ru.ozero.singboxprocess.SingboxEngineService")
            val intent = Intent().apply { this.component = component }
            val bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            if (!bound) {
                unbindService(conn, "bindRejected", connectionId)
                if (isCurrentConnection(connectionId, conn)) serviceConn = null
                return StartResult.Failure("bindService failed for SingboxEngineService — registered in manifest?")
            }
        }
        val connected = latch.await(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
        synchronized(bindLock) {
            if (!connected) {
                if (isCurrentConnection(connectionId, conn)) {
                    unlinkDeath()
                    proxy = null
                    engineProcessId = -1
                    unbindService(conn, "bindTimeout", connectionId)
                    connectionGeneration.incrementAndGet()
                    serviceConn = null
                }
                return StartResult.Failure("SingboxEngineService bind timeout after ${CONNECT_TIMEOUT_S}s")
            }
            return if (proxy == null) {
                if (isCurrentConnection(connectionId, conn)) {
                    serviceConn = null
                    unbindService(conn, "proxyNull", connectionId)
                }
                StartResult.Failure("SingboxEngineService proxy null after bind")
            } else {
                null
            }
        }
    }

    private fun clearPendingStart() {
        clearRuntimeState()
    }

    private fun clearRuntimeState() {
        pendingConfig = null
        pendingTunAutoSelect = false
        pendingSocksPort = 0
        pendingRuntimeOwnerId = 0
        activeAutoSelect = false
        activeTunAutoSelect = false
        activeSocksPort = 0
        activeProfileId = null
    }

    private fun isCurrentLifecycle(generation: Long): Boolean = lifecycleGeneration.get() == generation

    private fun isCurrentConnection(generation: Long, connection: ServiceConnection): Boolean =
        connectionGeneration.get() == generation && serviceConn === connection

    private fun close() {
        synchronized(bindLock) {
            connectionGeneration.incrementAndGet()
            unlinkDeath()
            proxy = null
            serviceConn?.let { unbindService(it, "close") }
            serviceConn = null
        }
    }

    private fun unlinkDeath() {
        val b = engineBinder
        val r = deathRecipient
        if (b != null && r != null) {
            runCatching { b.unlinkToDeath(r, 0) }.onFailure {
                logIpcFailure("unlinkToDeath", it, connectionGeneration.get(), engineProcessId)
            }
        }
        engineBinder = null
        deathRecipient = null
    }

    private fun logProcessExitInfo(processId: Int) {
        if (processId <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        engineScope.launch {
            val activityManager = context.getSystemService(ActivityManager::class.java) ?: return@launch
            var exit: android.app.ApplicationExitInfo? = null
            for (attempt in 0 until EXIT_INFO_ATTEMPTS) {
                exit = runCatching {
                    activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 64)
                        .firstOrNull { it.pid == processId }
                }.getOrNull()
                if (exit != null) break
                if (attempt < EXIT_INFO_ATTEMPTS - 1) delay(EXIT_INFO_RETRY_MS)
            }
            val checkpoints = SingboxRuntimeCheckpointStore.read(java.io.File(context.filesDir, "singbox"), processId)
            val resolvedExit = exit
            if (resolvedExit == null) {
                PersistentLoggers.warn(
                    TAG,
                    "engine process exit pid=$processId reason=unavailable checkpoints=${checkpoints.joinToString(" || ")}",
                )
                return@launch
            }
            val trace = runCatching {
                resolvedExit.traceInputStream?.bufferedReader()?.use { it.readText().take(2_000) }.orEmpty()
            }.getOrDefault("")
            PersistentLoggers.warn(
                TAG,
                "engine process exit pid=$processId reason=${resolvedExit.reason} status=${resolvedExit.status} " +
                    "importance=${resolvedExit.importance} pss=${resolvedExit.pss} rss=${resolvedExit.rss} " +
                    "timestamp=${resolvedExit.timestamp} " +
                    "description=${LogSanitizer.sanitize(resolvedExit.description.orEmpty())} " +
                    "trace=${LogSanitizer.sanitize(trace)} checkpoints=${checkpoints.joinToString(" || ")}",
            )
        }
    }

    private fun logIpcFailure(
        operation: String,
        failure: Throwable,
        generation: Long = lifecycleGeneration.get(),
        processId: Int = engineProcessId,
    ) {
        PersistentLoggers.warn(
            TAG,
            "operation=$operation stableCategory=ipc exceptionClass=${failure::class.java.simpleName} " +
                "sanitizedMessage=${LogSanitizer.sanitize(failure.message.orEmpty())} generation=$generation " +
                "processId=$processId profileId=${activeProfileId ?: "unknown"}",
        )
    }

    private fun unbindService(
        connection: ServiceConnection,
        operation: String,
        generation: Long = connectionGeneration.get(),
        processId: Int = engineProcessId,
    ) {
        runCatching { context.unbindService(connection) }.onFailure {
            logIpcFailure("unbindService.$operation", it, generation, processId)
        }
    }

    private fun allocateChainPort(): Int {
        val offset = chainPortCounter.getAndIncrement() % CHAIN_PORT_RANGE
        return CHAIN_PORT_BASE + offset
    }

    companion object {
        private const val TUN_DNS_V4 = "172.19.0.2"
        private const val TUN_DNS_V6 = "fdfe:dcba:9876::2"
        private const val CONNECT_TIMEOUT_S = 15L
        private const val STATS_POLL_MS = 1_000L
        private const val REMOTE_STOP_TIMEOUT_MS = 3_000L
        private const val ENGINE_STOP_TIMEOUT_MS = 4_000L
        private const val EXIT_INFO_ATTEMPTS = 8
        private const val EXIT_INFO_RETRY_MS = 250L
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

internal fun Throwable.safeExceptionClass(): String = this::class.simpleName ?: "Throwable"

private fun Throwable.safeFailureReason(): String {
    val exceptionClass = safeExceptionClass()
    val sanitizedMessage = LogSanitizer.sanitize(message.orEmpty()).take(256)
    return if (sanitizedMessage.isBlank()) exceptionClass else "$exceptionClass: $sanitizedMessage"
}

private fun RoutedProbeResult.Reason.probeFailureMessage(): String = when (this) {
    RoutedProbeResult.Reason.DNS -> "sing-box outbound DNS failed"
    RoutedProbeResult.Reason.CONNECT -> "sing-box outbound connect failed"
    RoutedProbeResult.Reason.TLS_CERTIFICATE -> "sing-box TLS certificate verification failed"
    RoutedProbeResult.Reason.TLS_HANDSHAKE -> "sing-box TLS handshake failed"
    RoutedProbeResult.Reason.TLS -> "sing-box outbound TLS failed"
    RoutedProbeResult.Reason.REMOTE_CLOSED -> "sing-box outbound closed by remote"
    RoutedProbeResult.Reason.TIMEOUT -> "sing-box outbound timed out"
    RoutedProbeResult.Reason.SOCKS_REPLY -> "sing-box SOCKS proxy rejected outbound"
    RoutedProbeResult.Reason.UNEXPECTED_RESPONSE ->
        "sing-box connectivity endpoint returned unexpected response"
    RoutedProbeResult.Reason.IO -> "sing-box outbound I/O failed"
    RoutedProbeResult.Reason.SOCKS_NOT_READY -> "sing-box SOCKS5 listener is not ready"
}

private const val TAG = "SingboxEngine"
