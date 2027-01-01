package ru.ozero.commonvpn

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

fun interface ProcessKiller {
    fun kill(pid: Int)
}

@AndroidEntryPoint
class OzeroVpnService : android.net.VpnService() {

    @Inject lateinit var chainOrchestrator: ChainOrchestrator

    @Inject lateinit var tunnelGateway: HevTunnelGateway

    @Inject lateinit var tunnelController: TunnelController

    @Inject lateinit var settingsRepository: ru.ozero.enginescore.settings.SettingsRepository

    @Inject lateinit var sessionStatsRecorder: SessionStatsRecorder

    @Inject lateinit var splitTunnelRulesProvider: SplitTunnelRulesProvider

    @Inject lateinit var healthMonitor: HealthMonitor

    @Inject lateinit var enginePlugins: Set<@JvmSuppressWildcards EnginePlugin>

    @Inject lateinit var runtimeFailureRouter: RuntimeFailureRouter

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val attemptHistory = AndroidEngineAttemptHistory.instance
    private val ownershipLock = Any()
    private val destroyed = AtomicBoolean(false)
    private val ownsRuntime = AtomicBoolean(false)
    private val sessionIdRef = AtomicReference<Long>(-1L)
    private val sessionStartMsRef = AtomicReference<Long>(0L)
    private val elapsedAnchorRef = AtomicReference<SessionElapsedAnchor?>(null)
    private val sessionStartAccounting = SessionStartAccounting(
        sessionIdRef, sessionStartMsRef, elapsedAnchorRef, SessionEndWrites.queue,
    )

    internal var processKiller: ProcessKiller = ProcessKiller { pid -> Process.killProcess(pid) }

    private val notificationFactory: OzeroNotificationFactory by lazy {
        OzeroNotificationFactory(this)
    }
    private val tunBuilderHelper: TunBuilderHelper by lazy { TunBuilderHelper(this) }
    private val statsLogger: TunnelStatsLogger by lazy {
        TunnelStatsLogger(
            scope = serviceScope,
            tunnelController = tunnelController,
            notificationFactory = notificationFactory,
            tunIfaceNameRef = tunIfaceNameRef,
            stopSignal = stopSignal,
            statsJobRef = statsJobRef,
            engineExtras = ::engineExtras,
        )
    }
    private val startSequenceState by lazy {
        StartSequenceState(
            tunFdRef = tunFdRef,
            tunIfaceNameRef = tunIfaceNameRef,
            lockdownStartupFdRef = lockdownStartupFdRef,
            sessionStartMsRef = sessionStartMsRef,
            sessionIdRef = sessionIdRef,
            stopping = stopping,
            elapsedAnchorRef = elapsedAnchorRef,
            sessionStartAccounting = sessionStartAccounting,
        )
    }
    private val startSequence: StartSequenceCoordinator by lazy {
        StartSequenceCoordinator(
            packageName = packageName,
            deps = StartSequenceCollaborators(
                enginePlugins = enginePlugins,
                chainOrchestrator = chainOrchestrator,
                tunnelController = tunnelController,
                tunnelGateway = tunnelGateway,
                healthMonitor = healthMonitor,
                tunBuilderHelper = tunBuilderHelper,
                engineWatchdog = engineWatchdog,
                statsLogger = statsLogger,
                splitTunnelRulesProvider = splitTunnelRulesProvider,
                settingsRepository = settingsRepository,
                sessionStatsRecorder = sessionStatsRecorder,
            ),
            state = startSequenceState,
            killswitchSetter = { killswitchCached = it },
            stopVpnRequest = { stopVpn() },
            attemptHistory = attemptHistory,
            physicalNetwork = ::physicalNetwork,
            configRevision = AndroidEngineAttemptHistory::revision,
            vpnPermissionGranted = { android.net.VpnService.prepare(this) == null },
        )
    }
    private val engineWatchdog: EngineWatchdogCoordinator by lazy {
        EngineWatchdogCoordinator(
            scope = serviceScope,
            healthMonitor = healthMonitor,
            enginePlugins = enginePlugins,
            tunnelController = tunnelController,
            chainOrchestrator = chainOrchestrator,
            tunnelGateway = tunnelGateway,
            notificationFactory = notificationFactory,
            tunFdRef = tunFdRef,
            lockdownStartupFdRef = lockdownStartupFdRef,
            statsJobRef = statsJobRef,
            stopping = stopping,
            starting = starting,
            killswitchProvider = { killswitchCached },
            stopVpnRequest = ::stopVpnForFailure,
            retryConfirmedFailure = ::retryConfirmedFailure,
        )
    }

    private fun retryConfirmedFailure(engineId: ru.ozero.enginescore.EngineId): Boolean {
        if (stopping.get() || !starting.compareAndSet(false, true)) return false
        val retry = startSequence.claimConfirmedFailure(engineId)
        if (retry == null) {
            starting.set(false)
            return false
        }
        val job = serviceScope.launch(start = CoroutineStart.LAZY) { retry() }
        val previous = startJobRef.get()
        if ((previous != null && !previous.isCompleted) || !startJobRef.compareAndSet(previous, job)) {
            starting.set(false)
            job.cancel()
            return false
        }
        job.invokeOnCompletion {
            if (startJobRef.compareAndSet(job, null)) starting.set(false)
        }
        if (stopping.get()) job.cancel() else job.start()
        return true
    }
    private val shutdownCoord: ShutdownCoordinator by lazy {
        ShutdownCoordinator(
            scope = serviceScope,
            sessionEndWrites = SessionEndWrites.queue,
            deps = ShutdownCollaborators(
                tunnelController = tunnelController,
                healthMonitor = healthMonitor,
                chainOrchestrator = chainOrchestrator,
                tunnelGateway = tunnelGateway,
                statsLogger = statsLogger,
                engineWatchdog = engineWatchdog,
                sessionStatsRecorder = sessionStatsRecorder,
            ),
            state = ShutdownState(
                tunFdRef = tunFdRef,
                tunIfaceNameRef = tunIfaceNameRef,
                lockdownStartupFdRef = lockdownStartupFdRef,
                sessionStartMsRef = sessionStartMsRef,
                sessionIdRef = sessionIdRef,
                startJobRef = startJobRef,
                shutdownJobRef = shutdownJobRef,
                starting = starting,
                stopping = stopping,
                stopSignal = stopSignal,
                elapsedAnchorRef = elapsedAnchorRef,
                sessionStartAccounting = sessionStartAccounting,
            ),
            latestStartIdProvider = { latestStartId.get() },
            stopForegroundRequest = {
                synchronized(ownershipLock) {
                    if (!destroyed.get()) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            },
            stopSelfRequest = { id ->
                synchronized(ownershipLock) { if (!destroyed.get()) stopSelf(id) }
            },
        )
    }
    private val actionDispatcher: OzeroVpnServiceActionDispatcher by lazy {
        OzeroVpnServiceActionDispatcher(
            latestStartIdSetter = { latestStartId.set(it) },
            isChainOrchestratorReady = { ::chainOrchestrator.isInitialized },
            enterForeground = { notificationFactory.enterForeground(this) },
            isTunnelIdle = { !ownsRuntime.get() || tunnelController.state.value is TunnelState.Idle },
            isStartPending = { starting.get() || runtimeConfigRestartInProgress.get() },
            isTerminalStopPending = { stopping.get() && !runtimeConfigRestartInProgress.get() },
            clearStopping = {
                if (shutdownJobRef.get()?.isCompleted != false) stopping.set(false)
            },
            stopSelf = { stopSelf(it) },
            startVpn = { explicit -> startVpn(explicit && !runtimeConfigRestartInProgress.get()) },
            stopVpn = { stopVpn() },
            restartVpn = { restartVpn() },
            requirePlatformTunnel = startSequenceState.platformRequest::requireTunnel,
            clearPlatformRequest = startSequenceState.platformRequest::clear,
        )
    }
    private val startCoordinator: OzeroVpnServiceStartCoordinator by lazy {
        OzeroVpnServiceStartCoordinator(
            deps = OzeroVpnServiceStartCoordinator.Dependencies(
                scope = serviceScope,
                startJobRef = startJobRef,
                shutdownJobRef = shutdownJobRef,
                starting = starting,
                stopping = stopping,
                stopSignal = stopSignal,
                runtimeConfigRestartCancelled = runtimeConfigRestartCancelled,
                runtimeConfigRestartInProgress = runtimeConfigRestartInProgress,
                shutdownJoinTimeoutMs = SHUTDOWN_JOIN_TIMEOUT_MS,
                externalVpnReleaseDelayMs = EXTERNAL_VPN_RELEASE_DELAY_MS,
                closeStaleTun = {
                    runCatching { tunFdRef.getAndSet(null)?.close() }
                        .onFailure { PersistentLoggers.warn(TAG, "startVpn: stale tunFd close threw: ${it.message}") }
                },
                onKillswitchReleased = { tunnelController.onKillswitchReleased() },
                logActiveExternalVpn = { logActiveExternalVpn() },
                loadTunnelLibrary = {
                    val tName = Thread.currentThread().name
                    val isMain = android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
                    PersistentLoggers.debug(TAG, "loadOnce begin thread=$tName main=$isMain")
                    runCatching { hev.TProxyService.loadOnce() }
                        .onFailure { PersistentLoggers.warn(TAG, "TProxyService.loadOnce threw: ${it.message}") }
                },
                isTunnelLibraryLoaded = { hev.TProxyService.libraryLoaded },
                onShutdownCancelled = {
                    synchronized(ownershipLock) {
                        if (!destroyed.get()) stopSelf(latestStartId.get())
                    }
                },
                acquireRuntime = {
                    if (ServiceTeardownBarrier.awaitIdle(TEARDOWN_WAIT_MS)) {
                        synchronized(ownershipLock) {
                            if (destroyed.get() || stopping.get()) {
                                false
                            } else {
                                ownsRuntime.set(true)
                                socketProtector?.let {
                                    ru.ozero.enginescore.VpnSocketProtectorHolder.bind(it, this::protect)
                                }
                                runtimeFailureRouter.bind(runtimeFailureHandler)
                                true
                            }
                        }
                    } else {
                        PersistentLoggers.warn(TAG, "start blocked by unfinished teardown")
                        synchronized(ownershipLock) {
                            if (!destroyed.get() && !stopping.get()) stopSelf(latestStartId.get())
                        }
                        false
                    }
                },
                startSequence = { explicit -> startSequence.run(explicit) },
            ),
        )
    }

    companion object {
        const val ACTION_START = "ru.ozero.vpn.ACTION_START"
        const val ACTION_STOP = "ru.ozero.vpn.ACTION_STOP"
        const val ACTION_RESTART_RUNTIME_CONFIG = "ru.ozero.vpn.ACTION_RESTART_RUNTIME_CONFIG"
        const val TUN_ADDRESS = TunBuilderHelper.TUN_ADDRESS
        const val TUN_PREFIX_LENGTH = TunBuilderHelper.TUN_PREFIX_LENGTH
        const val TUN_ADDRESS_V6 = TunBuilderHelper.TUN_ADDRESS_V6
        const val TUN_PREFIX_LENGTH_V6 = TunBuilderHelper.TUN_PREFIX_LENGTH_V6
        val TUN_DNS_SERVERS: List<String> = TunBuilderHelper.TUN_DNS_SERVERS
        private const val TAG = "OzeroVpnService"
        private const val SHUTDOWN_JOIN_TIMEOUT_MS = 7_000L
        private const val TEARDOWN_WAIT_MS = 15_000L
        internal const val REVOKE_KILL_DELAY_MS = 1_000L
        internal const val EXTERNAL_VPN_RELEASE_DELAY_MS = 750L
    }

    override fun onCreate() {
        PersistentLoggers.info(TAG, "onCreate before super")
        try {
            super.onCreate()
        } catch (t: Throwable) {
            PersistentLoggers.error(TAG, "super.onCreate threw — Hilt graph failure: ${t.message}", t)
            throw t
        }
        socketProtector = ru.ozero.enginescore.VpnSocketProtector { fd -> protect(fd) }
        acquireLocks()
        observeKillswitchSetting()
        PersistentLoggers.info(TAG, "onCreate after super (Hilt inject done)")
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = if (pm != null) {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ozero::vpn-service").also { it.acquire() }
        } else {
            null
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = if (wm != null) {
            wm.createWifiLock(mode, "ozero::vpn-service").also { it.acquire() }
        } else {
            null
        }
        PersistentLoggers.debug(TAG, "locks acquired")
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        PersistentLoggers.debug(TAG, "locks released")
    }

    private fun observeKillswitchSetting() {
        settingsRepository.settings
            .map { it.trafficMode == TrafficMode.TUN && it.killswitchEnabled }
            .distinctUntilChanged()
            .onEach { enabled ->
                killswitchCached = enabled
                PersistentLoggers.debug(TAG, "effective killswitch live update: $enabled")
            }
            .launchIn(serviceScope)
    }

    private var socketProtector: ru.ozero.enginescore.VpnSocketProtector? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val tunFdRef = AtomicReference<ParcelFileDescriptor?>(null)
    private val tunIfaceNameRef = AtomicReference<String?>(null)
    private val startJobRef = AtomicReference<Job?>(null)
    private val statsJobRef = AtomicReference<Job?>(null)
    private val shutdownJobRef = AtomicReference<Job?>(null)
    private val lockdownStartupFdRef = AtomicReference<ParcelFileDescriptor?>(null)
    private val starting = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val runtimeConfigRestartInProgress = AtomicBoolean(false)
    private val runtimeConfigRestartCancelled = AtomicBoolean(false)
    private val stopSignal = AtomicBoolean(false)
    private val latestStartId = AtomicInteger(-1)

    @Volatile
    private var killswitchCached: Boolean = false

    private val runtimeFailureHandler: (ru.ozero.enginescore.EngineId, String) -> Unit by lazy {
        { engineId, reason ->
            engineWatchdog.handleEngineFailure(engineId, reason)
            Unit
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed.get()) return OzeroVpnServiceStartResult.NOT_STICKY
        PersistentLoggers.info(TAG, "onStartCommand action=${intent?.action} startId=$startId")
        return actionDispatcher.dispatch(intent?.action, startId)
    }

    private fun startVpn() = startVpn(false)

    private fun startVpn(explicit: Boolean) {
        startCoordinator.start(explicit)
    }

    private fun engineExtras(): String {
        if (!::chainOrchestrator.isInitialized) return ""
        return runCatching {
            chainOrchestrator.activeEngines()
                .map { it.id.displayName }
                .joinToString(" + ")
        }.getOrDefault("")
    }

    private fun stopVpn() {
        synchronized(ownershipLock) {
            if (destroyed.get()) return
            if (!ownsRuntime.get()) {
                stopping.set(true)
                startJobRef.getAndSet(null)?.cancel()
                starting.set(false)
                stopSelf(latestStartId.get())
                return
            }
        }
        val coordinator = shutdownCoord
        synchronized(coordinator) {
            synchronized(ownershipLock) {
                if (destroyed.get()) return
                if (runtimeConfigRestartInProgress.get()) runtimeConfigRestartCancelled.set(true)
            }
            coordinator.stopVpn()
        }
    }

    private fun stopVpnForFailure(expected: TunnelState.Failed) {
        if (destroyed.get() || !ownsRuntime.get()) return
        val coordinator = shutdownCoord
        synchronized(coordinator) {
            synchronized(ownershipLock) {
                if (destroyed.get() || !ownsRuntime.get()) return
            }
            coordinator.stopVpnForFailure(expected) {
                synchronized(ownershipLock) {
                    if (runtimeConfigRestartInProgress.get()) runtimeConfigRestartCancelled.set(true)
                }
            }
        }
    }

    private fun restartVpn() {
        if (destroyed.get() || !ownsRuntime.get()) return
        val coordinator = shutdownCoord
        synchronized(coordinator) {
            synchronized(ownershipLock) {
                if (destroyed.get() || !ownsRuntime.get()) return
                if (!stopping.compareAndSet(false, true)) return
                runtimeConfigRestartCancelled.set(false)
                runtimeConfigRestartInProgress.set(true)
                stopping.set(false)
            }
            coordinator.stopVpn(callStopSelf = false)
        }
        serviceScope.launch {
            val shutdown = shutdownJobRef.get()
            shutdown?.join()
            synchronized(ownershipLock) {
                if (destroyed.get()) return@synchronized
                val restartCancelled = runtimeConfigRestartCancelled.get()
                val restartAllowed = shutdown?.isCancelled != true &&
                    !restartCancelled &&
                    !stopping.get()
                if (restartAllowed && notificationFactory.enterForeground(this@OzeroVpnService)) {
                    startVpn()
                } else {
                    runtimeConfigRestartInProgress.set(false)
                    runtimeConfigRestartCancelled.set(false)
                    stopSelf(latestStartId.get())
                }
            }
        }
    }

    /** Only a single validated non-VPN network is an unambiguous cache key. */
    private fun physicalNetwork(): Any? = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return@runCatching null
        cm.allNetworks.filter { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@filter false
            !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.singleOrNull()
    }.getOrNull()

    private fun logActiveExternalVpn(): Boolean {
        return runCatching {
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager ?: return@runCatching false
            val networks = cm.allNetworks
            var detected = false
            val myUid = android.os.Process.myUid()
            for (n in networks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (isOwnVpnNetwork(caps, myUid)) continue
                detected = true
                PersistentLoggers.warn(
                    TAG,
                    "external VPN active at start — caps=${caps.toString().take(120)}",
                )
            }
            detected
        }.getOrDefault(false)
    }

    // SENTINEL [project_vpn_slot_onrevoke_kill]: killProcess только в onRevoke (юзер запустил другой VPN).
    // Никогда не убивать процесс в onDestroy/stopVpn — это сломает re-connect и swipe-close persistence.
    override fun onRevoke() {
        PersistentLoggers.warn(
            TAG,
            "onRevoke — VPN permission revoked, will kill own process after " +
                "${REVOKE_KILL_DELAY_MS}ms to release Android VPN slot for other VPN apps",
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopVpn()
        super.onRevoke()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            {
                runCatching { tunFdRef.getAndSet(null)?.close() }
                PersistentLoggers.warn(TAG, "onRevoke kill pid=${android.os.Process.myPid()} — slot release")
                processKiller.kill(android.os.Process.myPid())
            },
            REVOKE_KILL_DELAY_MS,
        )
    }

    override fun onDestroy() {
        PersistentLoggers.info(TAG, "onDestroy entry")
        val owned = synchronized(ownershipLock) {
            if (!destroyed.compareAndSet(false, true)) return
            ownsRuntime.get()
        }
        releaseLocks()
        if (!owned) {
            startJobRef.getAndSet(null)?.cancel()
            releaseInstanceResources()
            super.onDestroy()
            return
        }
        // Publish the barrier before returning to Android's main loop.
        ServiceTeardownBarrier.launchTracked {
            try {
                val inFlight = synchronized(shutdownCoord) {
                    stopping.set(true)
                    shutdownJobRef.get()
                }
                if (inFlight != null) {
                    inFlight.join()
                    if (inFlight.isCancelled) shutdownCoord.performShutdown(callStopSelf = false)
                } else {
                    shutdownCoord.performShutdown(callStopSelf = false)
                }
            } finally {
                runCatching { healthMonitor.stop() }
                releaseInstanceResources()
            }
        }
        super.onDestroy()
    }

    private fun releaseInstanceResources() {
        socketProtector?.let { ru.ozero.enginescore.VpnSocketProtectorHolder.unbind(it) }
        runtimeFailureRouter.unbind(runtimeFailureHandler)
        serviceScope.cancel()
        runCatching { tunFdRef.getAndSet(null)?.close() }
    }
}

internal fun isOwnVpnNetwork(
    caps: android.net.NetworkCapabilities,
    myUid: Int,
): Boolean {
    if (android.os.Build.VERSION.SDK_INT < 29) return false
    val ownerUid = try {
        caps.ownerUid
    } catch (_: NoSuchMethodError) {
        return false
    }
    return ownerUid == myUid
}
