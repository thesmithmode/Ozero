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
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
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
import kotlinx.coroutines.flow.first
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
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxconfig.RecoveryFailureCategory
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.filterSingboxAutomaticProfilesByGroup
import ru.ozero.singboxfmt.protocolLabel
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

internal enum class BuildConfigFailureCategory {
    DESERIALIZATION,
    CANONICALIZATION,
    UNSUPPORTED_PROFILE,
    NO_SUPPORTED_AUTO_PROFILE,
    GENERATION,
    DECODE_FAILED,
    MIGRATION_AMBIGUOUS,
    PROTOCOL_MISMATCH,
    INVALID_REQUIRED_FIELDS,
    CONFIG_GENERATION_FAILED,
    LIBBOX_CONFIG_REJECTED,
}

internal sealed interface BuildConfigResult {
    data class Success(
        val json: String,
        val inputFailures: List<ProfileInputFailure> = emptyList(),
    ) : BuildConfigResult

    data class Failure(
        val category: BuildConfigFailureCategory,
        val reason: BeanSupportError? = null,
        val inputFailures: List<ProfileInputFailure> = emptyList(),
        val exceptionClass: String? = null,
    ) : BuildConfigResult {
        fun stableReason(): String = reason?.let { "profile rejected: $it" } ?: "config failed: $category"
    }
}

private fun RecoveryFailureCategory.toBuildConfigFailureCategory(): BuildConfigFailureCategory = when (this) {
    RecoveryFailureCategory.DECODE_FAILED -> BuildConfigFailureCategory.DECODE_FAILED
    RecoveryFailureCategory.MIGRATION_AMBIGUOUS -> BuildConfigFailureCategory.MIGRATION_AMBIGUOUS
    RecoveryFailureCategory.PROTOCOL_MISMATCH -> BuildConfigFailureCategory.PROTOCOL_MISMATCH
    RecoveryFailureCategory.INVALID_REQUIRED_FIELDS -> BuildConfigFailureCategory.INVALID_REQUIRED_FIELDS
    RecoveryFailureCategory.UNSUPPORTED_PROFILE -> BuildConfigFailureCategory.UNSUPPORTED_PROFILE
    RecoveryFailureCategory.CONFIG_GENERATION_FAILED -> BuildConfigFailureCategory.CONFIG_GENERATION_FAILED
    RecoveryFailureCategory.LIBBOX_CONFIG_REJECTED -> BuildConfigFailureCategory.LIBBOX_CONFIG_REJECTED
}

internal enum class ProfileInputStage {
    MISSING_PROFILE,
    SIZE,
    DESERIALIZATION,
    CANONICALIZATION,
    VALIDATION,
}

internal data class ProfileInputFailure(
    val index: Int,
    val stage: ProfileInputStage,
    val profileId: Long? = null,
    val reason: BeanSupportError? = null,
    val exceptionClass: String? = null,
)

private data class DecodedProfiles(
    val beans: List<AbstractBean>,
    val failures: List<ProfileInputFailure>,
)

private data class SingboxStorageSnapshot(
    val selectedProfileId: Long?,
    val savedBlob: ByteArray?,
    val dnsServers: List<String>,
    val profilesById: Map<Long, ProxyProfile>,
    val autoProfiles: List<ProxyProfile>,
    val chainProfileIds: List<Long>,
)

@Suppress("TooManyFunctions", "LargeClass")
class SingboxEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    @SingboxPrefs private val dataStore: DataStore<Preferences>,
    private val profileDao: ProxyProfileDao,
    private val proxyChainDao: ProxyChainDao,
    private val routingAdapter: SingboxRoutingAdapter? = null,
    private val endpointBinary: File? = null,
    private val onProcessDied: () -> Unit = {},
) : EnginePlugin, TunFdAcceptor {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    private fun buildPendingConfig(config: EngineConfig.Singbox, probeSocksPort: Int): BuildConfigResult {
        if (config.autoSelectBeanBlobs.isNotEmpty()) {
            val decoded = decodeProfiles(
                config.autoSelectBeanBlobs,
                config.autoSelectProfileIds,
                "auto-select",
                enforceSizeLimit = true,
            )
            if (decoded.beans.isEmpty()) {
                return BuildConfigResult.Failure(
                    BuildConfigFailureCategory.NO_SUPPORTED_AUTO_PROFILE,
                    inputFailures = decoded.failures,
                )
            }
            return runCatching {
                ConfigBuilder.buildSingboxAutoConfig(
                    decoded.beans.take(MAX_AUTO_SELECT_OUTBOUNDS),
                    probeSocksPort,
                    config.dnsServers,
                    config.ipv6Enabled,
                )
            }
                .fold(
                    onSuccess = { BuildConfigResult.Success(it, decoded.failures) },
                    onFailure = {
                        BuildConfigResult.Failure(
                            BuildConfigFailureCategory.GENERATION,
                            inputFailures = decoded.failures,
                            exceptionClass = it.safeExceptionClass(),
                        )
                    },
                )
        }
        val recovery = PersistedProfileRecovery.recover(config.beanBlob, config.protocolType)
        val bean = when (recovery) {
            is RecoveryResult.Success -> recovery.bean
            is RecoveryResult.Failure -> {
                return BuildConfigResult.Failure(
                    recovery.category.toBuildConfigFailureCategory(),
                    recovery.supportError,
                )
            }
        }
        val wrappers = decodeProfiles(
            config.chainBeanBlobs,
            config.chainProfileIds,
            "chain",
            enforceSizeLimit = false,
            missingProfileIds = config.missingChainProfileIds,
        )
        if (wrappers.failures.isNotEmpty()) {
            return BuildConfigResult.Failure(
                BuildConfigFailureCategory.UNSUPPORTED_PROFILE,
                inputFailures = wrappers.failures,
            )
        }
        val canonicalBean = runCatching { ConfigBuilder.canonicalBean(bean) }
            .getOrElse {
                return BuildConfigResult.Failure(
                    BuildConfigFailureCategory.CANONICALIZATION,
                    exceptionClass = it.safeExceptionClass(),
                )
            }
        val decision = ConfigBuilder.supportDecisionCanonical(canonicalBean)
        if (decision is BeanSupportDecision.Unsupported) {
            logRejectedProfile(null, canonicalBean.value, decision, "selected")
            return BuildConfigResult.Failure(BuildConfigFailureCategory.UNSUPPORTED_PROFILE, decision.error)
        }
        logCanonicalProfileSummary(config.profileId, canonicalBean.value)
        return runCatching {
            ConfigBuilder.buildSingboxConfigFromCanonical(
                canonicalBean,
                probeSocksPort,
                config.dnsServers,
                config.ipv6Enabled
            )
        }
            .mapCatching {
                if (wrappers.beans.isNotEmpty()) {
                    ConfigBuilder.buildProfileChainConfigFromCanonical(
                        canonicalBean,
                        wrappers.beans,
                        probeSocksPort,
                        config.dnsServers,
                        config.ipv6Enabled
                    )
                } else {
                    it
                }
            }
            .fold(
                onSuccess = { BuildConfigResult.Success(it) },
                onFailure = {
                    BuildConfigResult.Failure(
                        BuildConfigFailureCategory.GENERATION,
                        exceptionClass = it.safeExceptionClass(),
                    )
                },
            )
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
        val rawJson = if (proxyAutoSelect) {
            val decoded = decodeProfiles(
                config.autoSelectBeanBlobs,
                config.autoSelectProfileIds,
                "chain auto-select",
                enforceSizeLimit = true,
            )
            if (decoded.beans.isEmpty()) return StartResult.Failure("chain auto-select rejected")
            runCatching {
                ConfigBuilder.buildAutoChainConfig(
                    decoded.beans.take(MAX_AUTO_SELECT_OUTBOUNDS),
                    port,
                    upstream,
                    config.dnsServers,
                    config.ipv6Enabled,
                )
            }
                .getOrElse {
                    logConfigException("chain auto generation", it)
                    return StartResult.Failure("chain auto generation failed")
                }
        } else if (config.wireGuardConfig != null) {
            val wgConfig = requireNotNull(config.wireGuardConfig)
            runCatching {
                ConfigBuilder.buildWireGuardChainConfig(
                    wgConfig,
                    port,
                    upstream,
                    config.dnsServers,
                    config.ipv6Enabled,
                )
            }
                .getOrElse {
                    logConfigException("chain wireguard generation", it)
                    return StartResult.Failure("chain wireguard generation failed")
                }
        } else {
            val recovery = PersistedProfileRecovery.recover(config.beanBlob, config.protocolType)
            val bean = when (recovery) {
                is RecoveryResult.Success -> recovery.bean
                is RecoveryResult.Failure -> {
                    return StartResult.Failure(
                        recovery.supportError?.let { "chain selected profile rejected: $it" }
                            ?: "chain recovery failed: ${recovery.category}",
                    )
                }
            }
            val canonicalBean = runCatching { ConfigBuilder.canonicalBean(bean) }
                .getOrElse {
                    logConfigException("chain canonicalization", it)
                    return StartResult.Failure("chain canonicalization failed")
                }
            val decision = ConfigBuilder.supportDecisionCanonical(canonicalBean)
            if (decision is BeanSupportDecision.Unsupported) {
                logRejectedProfile(null, canonicalBean.value, decision, "chain selected")
                return StartResult.Failure("chain selected profile rejected: ${decision.error}")
            } else {
                logCanonicalProfileSummary(config.profileId, canonicalBean.value)
                val wrappers = decodeProxyWrappers(config, upstream)
                if (wrappers.failures.isNotEmpty()) return StartResult.Failure("chain wrapper rejected")
                runCatching {
                    if (wrappers.beans.isNotEmpty()) {
                        ConfigBuilder.buildProfileChainProxyConfigFromCanonical(
                            canonicalBean,
                            wrappers.beans,
                            port,
                            config.dnsServers,
                            config.ipv6Enabled,
                        )
                    } else {
                        ConfigBuilder.buildChainConfigFromCanonical(
                            canonicalBean,
                            port,
                            upstream,
                            config.dnsServers,
                            config.ipv6Enabled,
                        )
                    }
                }
                    .getOrElse {
                        logConfigException("chain generation", it)
                        return StartResult.Failure("chain generation failed")
                    }
            }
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

    private fun decodeProxyWrappers(
        config: EngineConfig.Singbox,
        upstream: ConfigBuilder.Upstream?,
    ): DecodedProfiles {
        return if (upstream == null) {
            decodeProfiles(
                config.chainBeanBlobs,
                config.chainProfileIds,
                "chain",
                enforceSizeLimit = false,
                missingProfileIds = config.missingChainProfileIds,
            )
        } else {
            DecodedProfiles(emptyList(), emptyList())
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
        runCatching {
            val stopped = p.stopAndWait(ownerId, REMOTE_STOP_TIMEOUT_MS)
            if (!stopped) PersistentLoggers.warn(TAG, "stop after routed probe failure timed out")
        }.onFailure { logConfigException("stop after routed probe failure", it) }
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
        val p = proxy ?: unconfirmedStopProxy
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
        loadStorageSnapshot()?.let { buildManualConfigFromSnapshot(settings, it) }
    }

    private fun buildManualConfigFromSnapshot(
        settings: SettingsModel?,
        snapshot: SingboxStorageSnapshot,
    ): EngineConfig? {
        val ipv6Enabled = settings?.ipv6Enabled ?: false
        runtimeIpv6Enabled = ipv6Enabled
        if (snapshot.selectedProfileId == SELECTED_AUTO) {
            val profiles = snapshot.autoProfiles
            if (profiles.isEmpty()) return null
            return EngineConfig.Singbox(
                beanBlob = ByteArray(0),
                protocolType = PROTOCOL_AUTO_SELECT,
                profileId = SELECTED_AUTO,
                autoSelectBeanBlobs = profiles.map { it.beanBlob },
                autoSelectProfileIds = profiles.map { it.id },
                dnsServers = snapshot.dnsServers,
                ipv6Enabled = ipv6Enabled,
                routingConfigJson = settings?.routingConfigJson,
            )
        }
        val selectedProfile = snapshot.selectedProfileId
            ?.takeIf { it != SELECTED_AUTO }
            ?.let(snapshot.profilesById::get)
        val selectedBlob = selectedProfile?.beanBlob
        val savedRecovery = snapshot.savedBlob
            ?.takeIf { selectedBlob == null && snapshot.selectedProfileId == null }
            ?.let(::recoverPersistedProfileWithoutProtocol)
        if (savedRecovery?.bean is ManualProfileBean) return null
        val blob = selectedBlob ?: savedRecovery?.let { KryoSerializer.serialize(it.bean) } ?: return null
        val type = selectedProfile?.protocolType ?: savedRecovery?.let { protocolTypeOf(it.bean) }
            ?: run {
                PersistentLoggers.warn(
                    TAG,
                    "singbox manual config rejected profileId=${snapshot.selectedProfileId ?: "unknown"} category=DESERIALIZATION",
                )
                return null
            }
        if (isManualProtocol(type)) {
            if (settings == null || settings.manualEngine != EngineId.SINGBOX ||
                settings.singboxUseByeDpiUpstream
            ) return null
            if (selectedProfile == null || snapshot.chainProfileIds.isNotEmpty() ||
                settings.routingConfigJson != null
            ) return null
        }
        val chainProfileIds = snapshot.chainProfileIds.filter { it != snapshot.selectedProfileId }
        val chainProfiles = chainProfileIds.map { id ->
            id to snapshot.profilesById[id]
        }
        return EngineConfig.Singbox(
            beanBlob = blob,
            protocolType = type,
            profileId = snapshot.selectedProfileId,
            chainBeanBlobs = chainProfiles.map { (_, profile) -> profile?.beanBlob ?: ByteArray(0) },
            chainProfileIds = chainProfileIds,
            missingChainProfileIds = chainProfiles
                .filter { (_, profile) -> profile == null }
                .map { it.first }
                .toSet(),
            dnsServers = snapshot.dnsServers,
            ipv6Enabled = ipv6Enabled,
            routingConfigJson = settings?.routingConfigJson,
        )
    }

    override suspend fun buildManualConfigAwaitingStorage(settings: SettingsModel?): EngineConfig? {
        return loadStorageSnapshot()?.let { buildManualConfigFromSnapshot(settings, it) }
    }

    private suspend fun loadStorageSnapshot(): SingboxStorageSnapshot? {
        for (attempt in 0 until STORAGE_SNAPSHOT_MAX_ATTEMPTS) {
            val initialPrefs = dataStore.data.first()
            val selectedProfileId = initialPrefs[SELECTED_PROFILE_KEY]
            val initialChainIds = if (selectedProfileId == SELECTED_AUTO) {
                emptyList()
            } else {
                proxyChainDao.getAll().map { it.profileId }
            }
            val requestedIds = buildSet {
                selectedProfileId?.takeIf { it != SELECTED_AUTO }?.let(::add)
                addAll(initialChainIds)
            }
            val profiles = if (selectedProfileId == SELECTED_AUTO) {
                loadAutomaticCandidates(initialPrefs)
            } else {
                requestedIds.mapNotNull { profileDao.getById(it) }
            }
            val finalChainIds = if (selectedProfileId == SELECTED_AUTO) {
                emptyList()
            } else {
                proxyChainDao.getAll().map { it.profileId }
            }
            val finalPrefs = dataStore.data.first()
            val confirmedProfiles = if (selectedProfileId == SELECTED_AUTO) {
                loadAutomaticCandidates(initialPrefs)
            } else {
                requestedIds.mapNotNull { profileDao.getById(it) }
            }
            val changedDuringRead =
                initialPrefs != finalPrefs ||
                    initialChainIds != finalChainIds ||
                    !profiles.sameRuntimeInputs(confirmedProfiles)
            if (changedDuringRead && attempt < STORAGE_SNAPSHOT_MAX_ATTEMPTS - 1) {
                continue
            }
            if (changedDuringRead) {
                PersistentLoggers.warn(
                    TAG,
                    "operation=loadStorageSnapshot stableCategory=convergence attempts=$STORAGE_SNAPSHOT_MAX_ATTEMPTS",
                )
                return null
            }
            val pinned = initialPrefs[SINGBOX_PINNED_PROFILE_KEY]
            if (pinned != null && pinned == selectedProfileId) {
                // Room can commit a refresh before its DataStore reconciliation has run.
                if (!initialPrefs.matchesSingboxPin(profiles.firstOrNull { it.id == pinned })) return null
            }
            val migratedProfiles = profiles.map { profile -> migrateProfileBlob(profile) }
            return SingboxStorageSnapshot(
                selectedProfileId = selectedProfileId,
                savedBlob = initialPrefs[BEAN_KEY],
                dnsServers = initialPrefs[SINGBOX_DNS_SERVERS_KEY]?.toList()?.ifEmpty { null }
                    ?: EngineConfig.Singbox.DEFAULT_DNS_SERVERS,
                profilesById = migratedProfiles.associateBy { it.id },
                autoProfiles = if (selectedProfileId == SELECTED_AUTO) {
                    autoSelectProfileWindow(migratedProfiles)
                } else {
                    emptyList()
                },
                chainProfileIds = initialChainIds,
            )
        }
        return null
    }

    private suspend fun loadAutomaticCandidates(prefs: Preferences): List<ProxyProfile> {
        val group = prefs[SINGBOX_AUTO_GROUP_KEY]
        val hasExclusions = prefs.asMap().any { (key, value) ->
            key.name.startsWith("singbox_auto_excluded_countries_") && value is Set<*> && value.isNotEmpty()
        }
        if (group == null && !hasExclusions) return profileDao.getAutoCandidatesFlow(MAX_AUTO_PROFILE_SCAN).first()
        val profiles = if (group == null) {
            profileDao.getAllFlow().first()
        } else {
            profileDao.getByGroupIdFlow(group).first()
        }
        val exclusions = profiles.map(ProxyProfile::groupId).distinct().associateWith {
            prefs[singboxExcludedCountriesKey(it)].orEmpty()
        }
        return filterSingboxAutomaticProfilesByGroup(
            profiles.filterNot { isManualProtocol(it.protocolType) },
            group, exclusions, MAX_AUTO_PROFILE_SCAN, ProxyProfile::groupId, ProxyProfile::name,
        )
    }

    private fun List<ProxyProfile>.sameRuntimeInputs(other: List<ProxyProfile>): Boolean =
        size == other.size &&
            zip(other).all { (left, right) ->
                left.id == right.id &&
                    left.protocolType == right.protocolType &&
                    left.beanBlob.contentEquals(right.beanBlob)
            }

    override fun buildProxyConfig(settings: SettingsModel?): EngineConfig? =
        buildManualConfig(settings)?.let { it as? EngineConfig.Singbox }?.copy(proxyMode = true)

    override suspend fun buildProxyConfigAwaitingStorage(settings: SettingsModel?): EngineConfig? =
        buildManualConfigAwaitingStorage(settings)?.let { it as? EngineConfig.Singbox }?.copy(proxyMode = true)

    private fun decodeProfiles(
        blobs: List<ByteArray>,
        profileIds: List<Long>,
        source: String,
        enforceSizeLimit: Boolean,
        missingProfileIds: Set<Long> = emptySet(),
    ): DecodedProfiles {
        val beans = mutableListOf<AbstractBean>()
        val failures = mutableListOf<ProfileInputFailure>()
        profileIds.forEachIndexed { index, profileId ->
            if (profileId in missingProfileIds && index >= blobs.size) {
                failures += ProfileInputFailure(index, ProfileInputStage.MISSING_PROFILE, profileId)
            }
        }
        blobs.forEachIndexed { index, blob ->
            val profileId = profileIds.getOrNull(index)
            if (profileId in missingProfileIds) {
                failures += ProfileInputFailure(index, ProfileInputStage.MISSING_PROFILE, profileId)
                return@forEachIndexed
            }
            if (enforceSizeLimit && blob.size > MAX_AUTO_SELECT_BLOB_BYTES) {
                failures += ProfileInputFailure(index, ProfileInputStage.SIZE, profileId)
                return@forEachIndexed
            }
            val bean = runCatching { KryoSerializer.deserialize<AbstractBean>(blob) }
                .getOrElse {
                    failures += ProfileInputFailure(
                        index,
                        ProfileInputStage.DESERIALIZATION,
                        profileId,
                        exceptionClass = it.safeExceptionClass(),
                    )
                    return@forEachIndexed
                }
            if (bean is ManualProfileBean) {
                failures += ProfileInputFailure(index, ProfileInputStage.VALIDATION, profileId)
                return@forEachIndexed
            }
            val canonical = runCatching { ConfigBuilder.canonicalBean(bean) }
                .getOrElse {
                    failures += ProfileInputFailure(
                        index,
                        ProfileInputStage.CANONICALIZATION,
                        profileId,
                        exceptionClass = it.safeExceptionClass(),
                    )
                    return@forEachIndexed
                }
            when (val decision = ConfigBuilder.supportDecisionCanonical(canonical)) {
                BeanSupportDecision.Supported -> {
                    logCanonicalProfileSummary(profileId, canonical.value)
                    beans += canonical.value
                }
                is BeanSupportDecision.Unsupported -> {
                    logRejectedProfile(profileId, canonical.value, decision, source)
                    failures += ProfileInputFailure(index, ProfileInputStage.VALIDATION, profileId, decision.error)
                }
            }
        }
        failures.forEach {
            PersistentLoggers.warn(
                TAG,
                "singbox input rejected source=$source index=${it.index} " +
                    "profileId=${it.profileId ?: "unknown"} stage=${it.stage} " +
                    "reason=${it.reason ?: "none"} exceptionClass=${it.exceptionClass ?: "none"}",
            )
        }
        return DecodedProfiles(beans, failures)
    }

    private fun logRejectedProfile(
        profileId: Long?,
        bean: AbstractBean,
        decision: BeanSupportDecision.Unsupported,
        source: String,
    ) {
        val standard = bean as? ru.ozero.singboxfmt.StandardV2RayBean
        PersistentLoggers.warn(
            TAG,
            "singbox profile rejected source=$source id=${profileId ?: "unknown"} " +
                "protocol=${bean.protocolLabel()} transport=${standard?.type.orEmpty()} " +
                "security=${standard?.security.orEmpty()} headerType=${standard?.headerType.orEmpty()} " +
                "hasSni=${standard?.sni?.isNotBlank() == true} hasHost=${standard?.host?.isNotBlank() == true} " +
                "reason=${decision.error}",
        )
    }

    private fun logConfigException(stage: String, throwable: Throwable) {
        PersistentLoggers.warn(
            TAG,
            "singbox config failure stage=$stage exceptionClass=${throwable.safeExceptionClass()}",
        )
    }

    private fun logCanonicalProfileSummary(profileId: Long?, bean: AbstractBean) {
        val standard = bean as? StandardV2RayBean ?: return
        val publicKeyLength = standard.realityPublicKey.length
        val shortIdLength = standard.realityShortId.length
        val publicKeyValid = runCatching {
            val padded = standard.realityPublicKey + "=".repeat((4 - publicKeyLength % 4) % 4)
            java.util.Base64.getUrlDecoder().decode(padded).size == 32
        }.getOrDefault(false)
        val shortIdValid = shortIdLength <= 16 &&
            shortIdLength % 2 == 0 &&
            standard.realityShortId.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        val serverIsIp = standard.serverAddress.trim('[', ']').let { address ->
            ':' in address ||
                address.split('.').let { parts ->
                    parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
                }
        }
        val flow = (bean as? VLESSBean)?.flow.orEmpty()
        PersistentLoggers.info(
            TAG,
            "singbox profile summary profileId=${profileId ?: "unknown"} protocol=${bean.protocolLabel()} " +
                "transport=${standard.type} security=${standard.security} flow=$flow serverIsIp=$serverIsIp " +
                "hasSni=${standard.sni.isNotBlank()} hasHost=${standard.host.isNotBlank()} " +
                "publicKeyLength=$publicKeyLength publicKeyValid=$publicKeyValid " +
                "shortIdLength=$shortIdLength shortIdValid=$shortIdValid fingerprint=${standard.realityFingerprint} " +
                "packetEncoding=${standard.packetEncoding} allowInsecure=${standard.allowInsecure}",
        )
    }

    private fun autoSelectProfileWindow(profiles: List<ProxyProfile>): List<ProxyProfile> {
        val selected = ArrayList<ProxyProfile>(MAX_AUTO_SELECT_OUTBOUNDS)
        val rejected = mutableMapOf<ProfileInputStage, Int>()
        val automaticProfiles = profiles.filterNot { isManualProtocol(it.protocolType) }
        for (profile in prioritizeSingboxAutoProfiles(automaticProfiles, MAX_AUTO_PROFILE_SCAN)) {
            val rejectionStage = autoProfileRejectionStage(profile)
            if (rejectionStage == null) {
                selected += profile
            } else {
                rejected[rejectionStage] = rejected.getOrDefault(rejectionStage, 0) + 1
            }
            if (selected.size == MAX_AUTO_SELECT_OUTBOUNDS) break
        }
        if (rejected.isNotEmpty()) {
            val rejectionSummary = rejected.toSortedMap().entries.joinToString { entry ->
                "${entry.key}=${entry.value}"
            }
            PersistentLoggers.warn(
                TAG,
                "auto-select skipped profiles=$rejectionSummary",
            )
        }
        return selected
    }

    private fun autoProfileRejectionStage(profile: ProxyProfile): ProfileInputStage? {
        if (profile.beanBlob.size > MAX_AUTO_SELECT_BLOB_BYTES) return ProfileInputStage.SIZE
        val bean = (PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType) as? RecoveryResult.Success)
            ?.bean ?: return ProfileInputStage.DESERIALIZATION
        if (bean is ManualProfileBean) return ProfileInputStage.VALIDATION
        val canonical = runCatching { ConfigBuilder.canonicalBean(bean) }
            .getOrElse { return ProfileInputStage.CANONICALIZATION }
        return when (ConfigBuilder.supportDecisionCanonical(canonical)) {
            BeanSupportDecision.Supported -> null
            is BeanSupportDecision.Unsupported -> ProfileInputStage.VALIDATION
        }
    }

    private suspend fun migrateProfileBlob(profile: ProxyProfile): ProxyProfile {
        val recovered = PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType)
            as? RecoveryResult.Success
            ?: return profile
        return profile.copy(beanBlob = KryoSerializer.serialize(recovered.bean))
    }

    private fun protocolTypeOf(bean: AbstractBean): Int? =
        PersistedProtocol.entries.singleOrNull { it.matches(bean) }?.id

    private fun recoverPersistedProfileWithoutProtocol(blob: ByteArray): RecoveryResult.Success? =
        PersistedProtocol.entries
            .mapNotNull { PersistedProfileRecovery.recover(blob, it) as? RecoveryResult.Success }
            .singleOrNull()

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
        private const val TAG = "SingboxEngine"
        private const val CONNECT_TIMEOUT_S = 15L
        private const val STATS_POLL_MS = 1_000L
        private const val REMOTE_STOP_TIMEOUT_MS = 3_000L
        private const val ENGINE_STOP_TIMEOUT_MS = 4_000L
        private const val EXIT_INFO_ATTEMPTS = 8
        private const val EXIT_INFO_RETRY_MS = 250L
        private const val STORAGE_SNAPSHOT_MAX_ATTEMPTS = 8
        private const val MAX_AUTO_SELECT_OUTBOUNDS = 50
        private const val MAX_AUTO_SELECT_BLOB_BYTES = 64 * 1024
        private const val MAX_AUTO_PROFILE_SCAN = 2_000
        private const val CHAIN_PORT_BASE = 49408
        private const val CHAIN_PORT_RANGE = 256
        private val chainPortCounter = java.util.concurrent.atomic.AtomicInteger(0)
        private val BEAN_KEY = byteArrayPreferencesKey("singbox_vless_bean")
        private val SELECTED_PROFILE_KEY = longPreferencesKey("singbox_selected_profile_id")
        val SINGBOX_DNS_SERVERS_KEY = stringSetPreferencesKey("singbox_dns_servers")
        const val SELECTED_AUTO = -1L
        const val PROTOCOL_AUTO_SELECT = -1
        const val PROTOCOL_VLESS = 0
        const val PROTOCOL_VMESS = 1
        const val PROTOCOL_TROJAN = 2
        const val PROTOCOL_SHADOWSOCKS = 3
    }
}

private fun Throwable.safeExceptionClass(): String = this::class.simpleName ?: "Throwable"

private fun Throwable.safeFailureReason(): String {
    val exceptionClass = safeExceptionClass()
    val sanitizedMessage = LogSanitizer.sanitize(message.orEmpty()).take(256)
    return if (sanitizedMessage.isBlank()) exceptionClass else "$exceptionClass: $sanitizedMessage"
}

private fun List<ProfileInputFailure>.failureCounts(): String =
    groupingBy { failure -> failure.reason?.name ?: failure.stage.name }
        .eachCount()
        .toSortedMap()
        .entries
        .joinToString(",") { (reason, count) -> "$reason:$count" }
        .ifEmpty { "none" }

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
