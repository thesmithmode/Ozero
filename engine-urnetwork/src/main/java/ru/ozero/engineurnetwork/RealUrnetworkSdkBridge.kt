package ru.ozero.engineurnetwork

import android.app.Application
import android.util.Log
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.IoLoop
import com.bringyour.sdk.LocalState
import com.bringyour.sdk.LocationsViewController
import com.bringyour.sdk.Sdk
import com.bringyour.sdk.Sub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

class SdkLocationToken(val sdk: ConnectLocation) : UrnetworkSdkBridge.LocationToken {
    override val countryCode: String? = runCatching { sdk.countryCode }.getOrNull()
    override val region: String? = runCatching { sdk.region.takeIf { it.isNotEmpty() } }.getOrNull()
    override val city: String? = runCatching { sdk.city.takeIf { it.isNotEmpty() } }.getOrNull()
    override val bestAvailable: Boolean =
        runCatching { sdk.connectLocationId?.bestAvailable == true }.getOrDefault(false)
}

internal enum class DeviceInitMode(val providePaused: Boolean) {
    FULL_START(providePaused = true),
    LOCATION_BROWSE(providePaused = true),
}

class RealUrnetworkSdkBridge private constructor(
    private val app: Application,
    private val appVersion: String = DEFAULT_APP_VERSION,
    private val onIoLoopDied: (String) -> Unit = {},
    private val configStore: UrnetworkConfigStore? = null,
    private val state: UrnetworkBridgeState,
) : UrnetworkSdkBridge,
    UrnetworkLocationOperations by state.locations,
    UrnetworkProvideOperations by state.provideOperations,
    UrnetworkTrafficMetrics by state.trafficMetrics {

    constructor(
        app: Application,
        appVersion: String = DEFAULT_APP_VERSION,
        onIoLoopDied: (String) -> Unit = {},
        configStore: UrnetworkConfigStore? = null,
    ) : this(app, appVersion, onIoLoopDied, configStore, UrnetworkBridgeState())

    private val locations = state.locations

    private val deviceRef = state.deviceRef
    private val ioLoopRef = AtomicReference<IoLoop?>(null)
    private val connectVcRef = state.connectVcRef
    private val controllerGeneration = state.controllerGeneration
    private val tunnelStartedRef = state.tunnelStartedRef
    private val connectIssuedRef = state.connectIssuedRef
    private val walletVcRef = state.walletVcRef
    private val unpaidBytesRef = state.unpaidBytesRef
    private val sharingTrafficLogged = AtomicBoolean(false)
    private val running = state.running
    private val cleanupUncertain = AtomicBoolean(false)
    private val runtimeCleanup = UrnetworkRuntimeCleanup(cleanupUncertain)
    private val cleanupInProgress = AtomicBoolean(false)
    private val pendingLoopCompletion = AtomicInteger(0)
    private val preferredLocationRef = state.preferredLocationRef
    private val bridgeScope = state.bridgeScope
    private val jwtRefresh = UrnetworkJwtRefresh(bridgeScope, configStore)
    private val contractStatusListener = UrnetworkContractStatusListener()
    private val payoutWalletSetup = UrnetworkPayoutWalletSetup()
    private val preferredLocationConnector = state.preferredLocationConnector
    private val provideControl = state.provideControl
    private val lifecycleMutex = state.lifecycleMutex
    private val subscriptionBalance = state.subscriptionBalance

    private val walletSetup = UrnetworkBridgeWalletSetup(
        state, sharingTrafficLogged, payoutWalletSetup,
    )
    private val startJobRef = AtomicReference<Job?>(null)
    private val attachJobRef = AtomicReference<Job?>(null)

    override suspend fun start(
        walletAddress: String,
        apiUrl: String,
        connectUrl: String,
        byClientJwt: String,
    ): UrnetworkSdkBridge.StartResult {
        if (byClientJwt.isBlank()) {
            return UrnetworkSdkBridge.StartResult.Failed("byClientJwt is blank")
        }
        val myJob = coroutineContext[Job]
            ?: return UrnetworkSdkBridge.StartResult.Failed("start called outside coroutine context")
        return lifecycleMutex.withLock {
            if (running.get()) {
                Log.i(TAG, "start: already running - idempotent success")
                return@withLock UrnetworkSdkBridge.StartResult.Success
            }
            startJobRef.set(myJob)
            try {
                if (ioLoopRef.get() != null || walletSetup.job != null) {
                    closeSessionUnderLock(releaseRuntime = false)
                }
                withTimeoutOrNull(SDK_INIT_TIMEOUT_MS) {
                    withContext(Dispatchers.Main.immediate) {
                        runStartOnMain(byClientJwt, walletAddress)
                    }
                } ?: run {
                    PersistentLoggers.error(TAG, "SDK init timed out after ${SDK_INIT_TIMEOUT_MS}ms")
                    cleanupOnFailure()
                    UrnetworkSdkBridge.StartResult.Failed("URnetwork SDK init timeout (30s)")
                }
            } finally {
                startJobRef.compareAndSet(myJob, null)
            }
        }
    }

    private suspend fun runStartOnMain(
        byClientJwt: String,
        walletAddress: String,
    ): UrnetworkSdkBridge.StartResult {
        val existingDevice = deviceRef.get()
        val device: DeviceLocal = if (existingDevice != null) {
            PersistentLoggers.debug(TAG, "node start: reusing existing node from prior session")
            val localState = runCatching { existingDevice.networkSpace?.asyncLocalState?.localState }.getOrNull()
            if (localState != null) {
                applyDeviceFields(existingDevice, localState, DeviceInitMode.FULL_START)
            } else {
                runCatching { existingDevice.providePaused = DeviceInitMode.FULL_START.providePaused }
                    .onFailure { PersistentLoggers.warn(TAG, "providePaused threw: ${it.message}") }
            }
            existingDevice
        } else {
            val space = try {
                UrnetworkRuntime.ensure(app)
            } catch (_: Throwable) {
                PersistentLoggers.error(TAG, "runtime ensure failed")
                cleanupOnFailure()
                return UrnetworkSdkBridge.StartResult.Failed("runtime ensure failed")
            }
            val localState = space.asyncLocalState?.localState
            if (localState == null) {
                PersistentLoggers.error(TAG, "asyncLocalState.localState is null - runtime not ready")
                cleanupOnFailure()
                return UrnetworkSdkBridge.StartResult.Failed("URnetwork localState not ready")
            }
            runCatching { localState.byClientJwt = byClientJwt }
                .onFailure { PersistentLoggers.warn(TAG, "set localState.byClientJwt threw: ${it.message}") }
            val instanceId = runCatching { localState.instanceId }.getOrNull()
            val d = try {
                Sdk.newDeviceLocalWithDefaults(
                    space,
                    byClientJwt,
                    UrnetworkDefaults.DEVICE_DESCRIPTION,
                    UrnetworkDefaults.DEVICE_SPEC,
                    appVersion,
                    instanceId,
                    false,
                )
            } catch (_: Throwable) {
                PersistentLoggers.error(TAG, "newDeviceLocalWithDefaults threw")
                cleanupOnFailure()
                return UrnetworkSdkBridge.StartResult.Failed("DeviceLocal init failed")
            }
            initStartProvideKeys(d, localState, bridgeScope)
            jwtRefresh.attachJwtRefreshListener(d, byClientJwt, "node")
            applyDeviceFields(d, localState, DeviceInitMode.FULL_START)
            PersistentLoggers.debug(TAG, "node start: instance created - fields applied")
            deviceRef.set(d)
            d
        }

        val cv = runCatching { device.openConnectViewController() }.getOrElse {
            PersistentLoggers.warn(TAG, "node start: routing controller threw: ${it.message}")
            null
        }
        if (cv == null) {
            PersistentLoggers.error(TAG, "node start: routing controller unavailable - start aborted")
            cleanupOnFailure()
            return UrnetworkSdkBridge.StartResult.Failed("ConnectViewController unavailable")
        }
        // The SDK may reuse a controller and deliver queued events after unsubscribe.
        controllerGeneration.incrementAndGet()
        unpaidBytesRef.set(0L)
        subscriptionBalance.clear()
        connectVcRef.set(cv)
        locations.attachConnectionStatusListener(cv)
        locations.attachSelectedLocationListener(cv)
        PersistentLoggers.debug(TAG, "node start: routing controller opened - endpoints available")

        contractStatusListener.attach(device)
        running.set(true)
        PersistentLoggers.info(TAG, "node start: ready - awaiting attach(fd)")
        walletSetup.startWalletSetup(device, walletAddress)
        return UrnetworkSdkBridge.StartResult.Success
    }

    override suspend fun stop() {
        cleanupInProgress.set(true)
        running.set(false)
        startJobRef.getAndSet(null)?.let { active ->
            if (active.isActive) {
                PersistentLoggers.warn(TAG, "stop: cancelling in-flight start() to release lifecycleMutex")
                active.cancel()
            }
        }
        attachJobRef.getAndSet(null)?.let { active ->
            if (active.isActive) {
                PersistentLoggers.warn(TAG, "stop: cancelling in-flight attachTun() to release lifecycleMutex")
                active.cancel()
            }
        }
        // The orchestrator can time out a stop. Resource ownership remains here
        // until the SDK has actually closed, even if the caller is cancelled.
        try {
            withContext(NonCancellable) {
                lifecycleMutex.withLock {
                    stopUnderLock()
                }
            }
        } catch (failure: Throwable) {
            cleanupUncertain.set(true)
            throw failure
        } finally {
            cleanupInProgress.set(false)
        }
    }

    private suspend fun stopUnderLock() = closeSessionUnderLock(releaseRuntime = true)

    private suspend fun closeSessionUnderLock(releaseRuntime: Boolean) {
        controllerGeneration.incrementAndGet()
        try {
            runCatching { bridgeScope.coroutineContext.cancelChildren() }
            // Join the exact wallet task before closing its SDK controller/device.
            // Its cancellation finalizer may still own a native listener.
            walletSetup.job?.cancelAndJoin()
            walletSetup.job = null
            val jwtRefreshSub = jwtRefresh.invalidateJwtRefreshListener()
            tunnelStartedRef.set(false)
            connectIssuedRef.set(false)
            sharingTrafficLogged.set(false)
            val completed = withContext(Dispatchers.Main.immediate) {
                withTimeoutOrNull(STOP_TIMEOUT_MS) {
                    contractStatusListener.detach()
                    locations.detachConnectionStatusListener()
                    locations.detachSelectedLocationListener()
                    jwtRefresh.closeJwtRefreshListener(jwtRefreshSub)
                    walletVcRef.getAndSet(null)?.also { vc ->
                        runCatching { vc.close() }
                            .onFailure {
                                cleanupUncertain.set(true)
                                PersistentLoggers.warn(TAG, "walletVc.close threw: ${it.message}")
                            }
                    }
                    connectVcRef.getAndSet(null)?.also { vc ->
                        runCatching { vc.disconnect() }
                            .onFailure {
                                cleanupUncertain.set(true)
                                PersistentLoggers.warn(TAG, "connectVc.disconnect threw: ${it.message}")
                            }
                        runCatching { vc.close() }
                            .onFailure {
                                cleanupUncertain.set(true)
                                PersistentLoggers.warn(TAG, "connectVc.close threw: ${it.message}")
                            }
                    }
                    val hadLoop = ioLoopRef.getAndSet(null)?.also { loop ->
                        runCatching { loop.close() }
                            .onFailure {
                                cleanupUncertain.set(true)
                                PersistentLoggers.warn(TAG, "ioLoop.close threw: ${it.message}")
                            }
                    } != null
                    if (!hadLoop) {
                        deviceRef.getAndSet(null)?.also { device -> closeDevice(device) }
                    } else {
                        deviceRef.set(null)
                    }
                    true
                }
            }
            if (completed == null) {
                cleanupUncertain.set(true)
                PersistentLoggers.warn(TAG, "stop timed out after ${STOP_TIMEOUT_MS}ms - refs cleared")
            }
            if (!releaseRuntime) return
            runtimeCleanup.release()
        } finally {
            running.set(false)
        }
    }

    private fun closeDevice(device: DeviceLocal) {
        runCatching { device.setTunnelStarted(false) }
            .onFailure {
                cleanupUncertain.set(true)
                PersistentLoggers.warn(TAG, "setTunnelStarted(false) threw: ${it.message}")
            }
        runCatching { device.close() }
            .onFailure {
                cleanupUncertain.set(true)
                PersistentLoggers.warn(TAG, "device.close threw: ${it.message}")
            }
    }

    override fun isRunning(): Boolean = running.get()

    override fun isStopConfirmed(): Boolean =
        !running.get() &&
            !cleanupInProgress.get() &&
            !cleanupUncertain.get() &&
            pendingLoopCompletion.get() == 0

    override fun contractStatus(): StateFlow<UrnetworkSdkBridge.ContractStatusSnapshot> =
        contractStatusListener.status

    override fun openLocationsViewController(): LocationsViewController? {
        if (!running.get() && deviceRef.get() == null) return null
        return runCatching { deviceRef.get()?.openLocationsViewController() }.getOrElse {
            PersistentLoggers.warn(TAG, "openLocationsViewController threw: ${it.message}")
            null
        }
    }

    override fun isDeviceAvailable(): Boolean = deviceRef.get() != null

    override suspend fun initDeviceForLocations(byClientJwt: String, walletAddress: String): Boolean {
        if (byClientJwt.isBlank()) return false
        if (deviceRef.get() != null) return true
        return lifecycleMutex.withLock {
            if (!running.get() && ioLoopRef.get() != null) closeSessionUnderLock(releaseRuntime = false)
            if (deviceRef.get() != null) return@withLock true
            withContext(Dispatchers.Main.immediate) {
                ensureDeviceOnMain(byClientJwt)
            }
        }
    }

    private suspend fun ensureDeviceOnMain(byClientJwt: String): Boolean {
        val space = runCatching { UrnetworkRuntime.ensure(app) }.getOrNull() ?: run {
            PersistentLoggers.warn(TAG, "initDeviceForLocations: runtime ensure failed")
            return false
        }
        val localState = space.asyncLocalState?.localState ?: run {
            PersistentLoggers.warn(TAG, "initDeviceForLocations: localState null")
            return false
        }
        runCatching { localState.byClientJwt = byClientJwt }
        val instanceId = runCatching { localState.instanceId }.getOrNull()
        val device = runCatching {
            Sdk.newDeviceLocalWithDefaults(
                space,
                byClientJwt,
                UrnetworkDefaults.DEVICE_DESCRIPTION,
                UrnetworkDefaults.DEVICE_SPEC,
                appVersion,
                instanceId,
                false,
            )
        }.getOrNull() ?: run {
            PersistentLoggers.warn(TAG, "initDeviceForLocations: newDeviceLocalWithDefaults returned null")
            return false
        }
        runCatching {
            val keys = localState.provideSecretKeys
            if (keys != null) {
                device.loadProvideSecretKeys(keys)
                Log.i(TAG, "ensureDevice: provideSecretKeys loaded - stable provider identity")
            } else {
                var sub: Sub? = null
                sub = device.addProvideSecretKeysListener { generated ->
                    bridgeScope.launch(Dispatchers.Main.immediate + NonCancellable) {
                        runCatching { localState.provideSecretKeys = generated }
                            .onSuccess { Log.i(TAG, "ensureDevice: provideSecretKeys generated and persisted") }
                            .onFailure { PersistentLoggers.warn(TAG, "ensureDevice: persist keys: ${it.message}") }
                        runCatching { sub?.close() }
                    }
                }
                device.initProvideSecretKeys()
                Log.i(TAG, "ensureDevice: provideSecretKeys not found - generating new keys")
            }
        }
        jwtRefresh.attachJwtRefreshListener(device, byClientJwt, "ensureDevice")
        applyDeviceFields(device, localState, DeviceInitMode.LOCATION_BROWSE)
        deviceRef.set(device)
        Log.i(TAG, "initDeviceForLocations: device ready for location browse - applyDeviceFields done")
        return true
    }

    override fun applyPerformanceProfile(windowType: UrnetworkWindowType, fixedIpSize: Boolean, allowDirect: Boolean) =
        state.provideOperations.applyPerformanceProfile(windowType, fixedIpSize, allowDirect)

    override suspend fun attachTun(tunFd: Int): UrnetworkSdkBridge.AttachResult =
        attachTun(tunFd, issueConsumerConnect = true)

    override suspend fun attachRelayTun(tunFd: Int): UrnetworkSdkBridge.AttachResult =
        attachTun(tunFd, issueConsumerConnect = false)

    private suspend fun attachTun(
        tunFd: Int,
        issueConsumerConnect: Boolean,
    ): UrnetworkSdkBridge.AttachResult {
        if (tunFd < 0) {
            return UrnetworkSdkBridge.AttachResult.Failed("invalid fd=$tunFd")
        }
        val myJob = coroutineContext[Job]
            ?: return UrnetworkSdkBridge.AttachResult.Failed("attachTun called outside coroutine context")
        attachJobRef.set(myJob)
        return try {
            lifecycleMutex.withLock { attachTunUnderLock(tunFd, issueConsumerConnect) }
        } finally {
            attachJobRef.compareAndSet(myJob, null)
        }
    }

    private suspend fun attachTunUnderLock(
        tunFd: Int,
        issueConsumerConnect: Boolean,
    ): UrnetworkSdkBridge.AttachResult {
        if (!running.get()) {
            return UrnetworkSdkBridge.AttachResult.Failed("bridge stopped - attachTun aborted")
        }
        val device = deviceRef.get()
            ?: return UrnetworkSdkBridge.AttachResult.Failed("DeviceLocal not initialised - call start() first")
        if (ioLoopRef.get() != null) {
            return UrnetworkSdkBridge.AttachResult.Failed("IoLoop already attached")
        }
        val cv = connectVcRef.get()
            ?: return UrnetworkSdkBridge.AttachResult.Failed(
                "ConnectViewController not initialised - call start() first",
            )
        return withContext(Dispatchers.Main.immediate) {
            try {
                val capturedDevice = device
                val ended = AtomicBoolean(false)
                val callback = UrnetworkIoLoopCallback(
                    deviceRef, running, tunnelStartedRef, connectIssuedRef,
                    pendingLoopCompletion, ::closeDevice, onIoLoopDied,
                ).create(capturedDevice, ended)
                pendingLoopCompletion.incrementAndGet()
                val loop = Sdk.newIoLoop(capturedDevice, tunFd, callback)
                ioLoopRef.set(loop)
                if (ended.get()) return@withContext UrnetworkSdkBridge.AttachResult.Failed("IoLoop ended during attach")
                runCatching { device.setTunnelStarted(true) }
                    .onSuccess { tunnelStartedRef.set(true) }
                    .onFailure { PersistentLoggers.warn(TAG, "setTunnelStarted(true) threw: ${it.message}") }
                if (ended.get()) {
                    tunnelStartedRef.set(false)
                    return@withContext UrnetworkSdkBridge.AttachResult.Failed("IoLoop ended during attach")
                }
                val providePausedNow = runCatching { device.providePaused }.getOrNull()
                Log.i(TAG, "tunnelStarted fd=$tunFd providePaused=$providePausedNow")
                if (issueConsumerConnect) {
                    val preferred = preferredLocationRef.get()
                    if (preferred != null) {
                        Log.i(TAG, "IoLoop fd=$tunFd tunnelStarted preferredLocation=${preferred.summary()}")
                        preferredLocationConnector.connect(preferred, capturedDevice, cv)
                        connectIssuedRef.set(true)
                    } else {
                        runCatching { cv.connectBestAvailable() }
                            .onSuccess { connectIssuedRef.set(true) }
                            .onFailure { PersistentLoggers.warn(TAG, "connectBestAvailable threw: ${it.message}") }
                        Log.i(TAG, "IoLoop fd=$tunFd tunnelStarted connectBestAvailable called")
                    }
                } else {
                    Log.i(TAG, "IoLoop fd=$tunFd tunnelStarted relay attach")
                }
                if (ended.get()) {
                    connectIssuedRef.set(false)
                    return@withContext UrnetworkSdkBridge.AttachResult.Failed("IoLoop ended during attach")
                }
                UrnetworkSdkBridge.AttachResult.Success
            } catch (t: Throwable) {
                PersistentLoggers.error(TAG, "newIoLoop threw: ${t.message}")
                UrnetworkSdkBridge.AttachResult.Failed("newIoLoop failed: ${t.message}")
            }
        }
    }

    private suspend fun cleanupOnFailure() {
        if (running.get()) return
        tunnelStartedRef.set(false)
        connectIssuedRef.set(false)
        val jwtRefreshSub = jwtRefresh.invalidateJwtRefreshListener()
        withContext(Dispatchers.Main.immediate) {
            jwtRefresh.closeJwtRefreshListener(jwtRefreshSub)
            deviceRef.getAndSet(null)?.also { device ->
                runCatching { device.close() }.onFailure { cleanupUncertain.set(true) }
            }
        }
    }

    private companion object {
        const val TAG = "RealUrnetworkSdkBridge"
        const val SDK_INIT_TIMEOUT_MS = 30_000L
        const val STOP_TIMEOUT_MS = 3_000L
        const val DEFAULT_APP_VERSION = "0.0.2"
    }
}

private fun initStartProvideKeys(d: DeviceLocal, localState: LocalState, bridgeScope: CoroutineScope) {
    runCatching {
        val keys = localState.provideSecretKeys
        if (keys != null) {
            d.loadProvideSecretKeys(keys)
            PersistentLoggers.debug(TAG, "node start: session keys loaded - stable identity")
        } else {
            var sub: Sub? = null
            sub = d.addProvideSecretKeysListener { generated ->
                bridgeScope.launch(Dispatchers.Main.immediate + NonCancellable) {
                    runCatching { localState.provideSecretKeys = generated }
                        .onSuccess {
                            PersistentLoggers.debug(TAG, "node start: session keys generated and persisted")
                        }
                        .onFailure {
                            PersistentLoggers.warn(TAG, "node start: session keys persist threw: ${it.message}")
                        }
                    runCatching { sub?.close() }
                }
            }
            d.initProvideSecretKeys()
            PersistentLoggers.debug(TAG, "node start: session keys absent - generating new identity")
        }
    }.onFailure {
        PersistentLoggers.warn(TAG, "node start: session keys init threw: ${it.message}")
    }
}

private fun applyDeviceFields(
    device: DeviceLocal,
    localState: LocalState,
    deviceInitMode: DeviceInitMode,
) {
    val normalizedControlMode = UrnetworkProvideControlMode.ALWAYS.rawValue
    val effectiveProvideMode = Sdk.ProvideModePublic
    runCatching { localState.provideControlMode = normalizedControlMode }
        .onFailure { PersistentLoggers.warn(TAG, "localState provideControlMode threw: ${it.message}") }
    runCatching { localState.provideMode = effectiveProvideMode }
        .onFailure { PersistentLoggers.warn(TAG, "localState provideMode threw: ${it.message}") }
    val connectLocation = runCatching { localState.connectLocation }.getOrNull()
        ?.takeIf { it.isMeaningfulConnectLocation() }
        ?: bestAvailableConnectLocation()
    val defaultLocation = runCatching { localState.defaultLocation }.getOrNull() ?: connectLocation
    val effectiveProvideNetworkMode = UrnetworkProvideNetworkMode.fromRaw(localState.provideNetworkMode).rawValue
    runCatching { localState.provideNetworkMode = effectiveProvideNetworkMode }
        .onFailure { PersistentLoggers.warn(TAG, "localState provideNetworkMode threw: ${it.message}") }
    runCatching { device.providePaused = deviceInitMode.providePaused }
        .onFailure { PersistentLoggers.warn(TAG, "providePaused threw: ${it.message}") }
    runCatching { device.routeLocal = localState.routeLocal }
    runCatching { device.provideMode = effectiveProvideMode }
    runCatching { localState.connectLocation = connectLocation }
    runCatching { localState.defaultLocation = defaultLocation }
    runCatching { device.connectLocation = connectLocation }
    runCatching { device.defaultLocation = defaultLocation }
    runCatching { device.canShowRatingDialog = localState.canShowRatingDialog }
    runCatching { device.provideControlMode = normalizedControlMode }
    runCatching { device.vpnInterfaceWhileOffline = localState.vpnInterfaceWhileOffline }
    runCatching { device.canRefer = localState.canRefer }
    runCatching { device.allowForeground = localState.allowForeground }
    runCatching { device.provideNetworkMode = effectiveProvideNetworkMode }
    runCatching { device.canPromptIntroFunnel = localState.canPromptIntroFunnel }
    runCatching { device.performanceProfile = localState.performanceProfile }
}

private const val TAG = "RealUrnetworkSdkBridge"
