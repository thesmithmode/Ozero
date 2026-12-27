package ru.ozero.engineurnetwork

import android.app.Application
import android.util.Log
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationId
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.IoLoop
import com.bringyour.sdk.IoLoopDoneCallback
import com.bringyour.sdk.LocalState
import com.bringyour.sdk.LocationsViewController
import com.bringyour.sdk.PerformanceProfile
import com.bringyour.sdk.Sdk
import com.bringyour.sdk.Sub
import com.bringyour.sdk.SubscriptionBalanceCallback
import com.bringyour.sdk.WalletViewController
import com.bringyour.sdk.WindowSizeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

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

@Suppress("TooManyFunctions", "LargeClass")
class RealUrnetworkSdkBridge(
    private val app: Application,
    private val appVersion: String = DEFAULT_APP_VERSION,
    private val onIoLoopDied: (String) -> Unit = {},
    private val configStore: UrnetworkConfigStore? = null,
) : UrnetworkSdkBridge {

    private val deviceRef = AtomicReference<DeviceLocal?>(null)
    private val ioLoopRef = AtomicReference<IoLoop?>(null)
    private val connectVcRef = AtomicReference<ConnectViewController?>(null)
    private val controllerGeneration = AtomicLong(0L)
    private val connectionStatusSubRef = AtomicReference<Sub?>(null)
    private val selectedLocationSubRef = AtomicReference<Sub?>(null)
    private val jwtRefreshSubRef = AtomicReference<Sub?>(null)
    private val jwtRefreshGeneration = AtomicLong(0L)
    private val jwtRefreshValueRef = AtomicReference<String?>(null)
    private val jwtRefreshPersistMutex = Mutex()
    private val connectionStatusRef = AtomicReference<String?>(null)
    private val tunnelStartedRef = AtomicBoolean(false)
    private val connectIssuedRef = AtomicBoolean(false)
    private val walletVcRef = AtomicReference<WalletViewController?>(null)
    private val unpaidBytesRef = AtomicReference(0L)
    private val sharingTrafficLogged = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val cleanupUncertain = AtomicBoolean(false)
    private val cleanupInProgress = AtomicBoolean(false)
    private val pendingLoopCompletion = AtomicInteger(0)
    private val preferredLocationRef = AtomicReference<UrnetworkLocationSelection?>(null)
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val contractStatusListener = UrnetworkContractStatusListener()
    private val payoutWalletSetup = UrnetworkPayoutWalletSetup()
    private val preferredLocationConnector = UrnetworkPreferredLocationConnector(bridgeScope)
    private val apiHelper = UrnetworkApiHelper(deviceRef, running)
    private val subscriptionBalanceRef =
        AtomicReference<UrnetworkSdkBridge.SubscriptionBalanceSnapshot?>(null)
    private val lifecycleMutex = Mutex()

    // Owned by lifecycleMutex; never let a deferred wallet setup outlive its session.
    private var walletSetupJob: Job? = null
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
                if (ioLoopRef.get() != null || walletSetupJob != null) {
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
            } catch (t: Throwable) {
                PersistentLoggers.error(TAG, "runtime ensure failed: ${t.message}")
                cleanupOnFailure()
                return UrnetworkSdkBridge.StartResult.Failed("runtime ensure failed: ${t.message}")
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
            } catch (t: Throwable) {
                PersistentLoggers.error(TAG, "newDeviceLocalWithDefaults threw: ${t.message}")
                cleanupOnFailure()
                return UrnetworkSdkBridge.StartResult.Failed("DeviceLocal init failed: ${t.message}")
            }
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
            attachJwtRefreshListener(d, byClientJwt, "node")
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
        subscriptionBalanceRef.set(null)
        connectVcRef.set(cv)
        attachConnectionStatusListener(cv)
        attachSelectedLocationListener(cv)
        PersistentLoggers.debug(TAG, "node start: routing controller opened - endpoints available")

        contractStatusListener.attach(device)
        running.set(true)
        PersistentLoggers.info(TAG, "node start: ready - awaiting attach(fd)")
        startWalletSetup(device, walletAddress)
        return UrnetworkSdkBridge.StartResult.Success
    }

    private fun startWalletSetup(device: DeviceLocal, walletAddress: String) {
        val generation = controllerGeneration.get()
        // The SDK operations belong on Main. Do not bounce through an IO
        // worker that could attempt to switch dispatchers after Stop.
        val job = bridgeScope.launch(Dispatchers.Main, start = CoroutineStart.LAZY) {
            setupWalletControllerAndPipeline(device, walletAddress, generation)
        }
        walletSetupJob = job
        job.start()
    }

    private fun ownsWalletSetup(device: DeviceLocal, generation: Long): Boolean =
        running.get() && controllerGeneration.get() == generation && deviceRef.get() === device

    private suspend fun setupWalletControllerAndPipeline(
        device: DeviceLocal,
        walletAddress: String,
        generation: Long,
    ) {
        if (!ownsWalletSetup(device, generation)) return
        val walletVcStarted = runCatching {
            val walletVc = device.openWalletViewController() ?: return
            if (!ownsWalletSetup(device, generation)) {
                runCatching { walletVc.close() }
                return
            }
            walletVcRef.set(walletVc)
            walletVc.addUnpaidByteCountListener { ubc ->
                if (generation != controllerGeneration.get() || !running.get()) return@addUnpaidByteCountListener
                unpaidBytesRef.set(ubc)
                if (ubc > 0L && sharingTrafficLogged.compareAndSet(false, true)) {
                    PersistentLoggers.debug(
                        TAG,
                        "relay sharing: traffic forwarded - accumulated_bytes=$ubc " +
                            "(peer consumed bandwidth, accumulator active)",
                    )
                }
            }
            walletVc.start()
            walletVc.fetchTransferStats()
            PersistentLoggers.debug(TAG, "node start: account controller opened - metrics listener attached")
            walletVc
        }.onFailure {
            PersistentLoggers.warn(TAG, "node start: account controller init threw: ${it.message}")
        }.getOrNull() ?: return
        val bound = payoutWalletSetup.configure(walletVcStarted, walletAddress)
        if (bound) {
            PersistentLoggers.debug(
                TAG,
                "relay sharing: endpoint bound - accumulator armed, traffic-forwarding ready",
            )
        } else {
            PersistentLoggers.warn(
                TAG,
                "relay sharing: endpoint deferred - accumulator pending registration, retry on next start",
            )
        }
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
            walletSetupJob?.cancelAndJoin()
            walletSetupJob = null
            val jwtRefreshSub = invalidateJwtRefreshListener()
            tunnelStartedRef.set(false)
            connectIssuedRef.set(false)
            sharingTrafficLogged.set(false)
            val completed = withContext(Dispatchers.Main.immediate) {
                withTimeoutOrNull(STOP_TIMEOUT_MS) {
                    contractStatusListener.detach()
                    detachConnectionStatusListener()
                    detachSelectedLocationListener()
                    closeJwtRefreshListener(jwtRefreshSub)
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
            val releaseOutcome = runCatching {
                withContext(Dispatchers.Main.immediate) {
                    withTimeoutOrNull(RUNTIME_RELEASE_TIMEOUT_MS) { UrnetworkRuntime.release() }
                }
            }
            val released = when {
                releaseOutcome.isFailure -> {
                    PersistentLoggers.warn(
                        TAG,
                        "runtime release threw: ${releaseOutcome.exceptionOrNull()?.message} - " +
                            "Go runtime may hold UDP/file handles, URnetwork app may crash",
                    )
                    false
                }
                releaseOutcome.getOrNull() == null -> {
                    PersistentLoggers.warn(
                        TAG,
                        "runtime release timed out after ${RUNTIME_RELEASE_TIMEOUT_MS}ms - " +
                            "Sdk.freeMemory hung, Go-runtime resources may leak",
                    )
                    false
                }
                releaseOutcome.getOrNull() == false -> false
                else -> true
            }
            if (released) {
                Log.i(TAG, "stop complete - runtime released")
            } else {
                cleanupUncertain.set(true)
                PersistentLoggers.warn(TAG, "stop complete - runtime release not confirmed")
            }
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

    override fun connectTo(location: UrnetworkSdkBridge.LocationToken) {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "connectTo skipped - bridge not running")
            return
        }
        val sdkLoc = (location as? SdkLocationToken)?.sdk ?: return
        val cv = connectVcRef.get() ?: return
        runCatching { cv.connect(sdkLoc) }
            .onSuccess {
                persistConnectLocation(sdkLoc)
                connectIssuedRef.set(true)
            }
            .onFailure { PersistentLoggers.warn(TAG, "connect threw: ${it.message}") }
    }

    override fun connectBestAvailable() {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "connectBestAvailable skipped - bridge not running")
            return
        }
        val cv = connectVcRef.get() ?: return
        runCatching { cv.connectBestAvailable() }
            .onSuccess {
                persistLocalConnectLocation(bestAvailableConnectLocation())
                connectIssuedRef.set(true)
            }
            .onFailure { PersistentLoggers.warn(TAG, "connectBestAvailable threw: ${it.message}") }
    }

    override fun selectedLocation(): UrnetworkSdkBridge.LocationToken? {
        if (!running.get()) return null
        val loc = runCatching { connectVcRef.get()?.selectedLocation }.getOrNull() ?: return null
        return SdkLocationToken(loc)
    }

    override fun selectedLocationInfo(): UrnetworkSdkBridge.LocationInfo? {
        if (!running.get()) return null
        val loc = runCatching { connectVcRef.get()?.selectedLocation }.getOrNull() ?: return null
        val country = runCatching { loc.country }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runCatching { loc.name }.getOrNull()?.takeIf { it.isNotBlank() }
        val code = runCatching { loc.countryCode?.trim()?.uppercase() }.getOrNull()
            ?.takeIf { it.length == 2 }
        val name = runCatching { loc.name }.getOrNull()?.takeIf { it.isNotBlank() }
        return UrnetworkSdkBridge.LocationInfo(country = country, countryCode = code, name = name)
    }

    override fun setPreferredLocation(selection: UrnetworkLocationSelection?) {
        val cleaned = selection?.normalized()
        preferredLocationRef.set(cleaned)
        Log.i(TAG, "preferredLocation set to ${cleaned?.summary() ?: "<auto>"}")
    }

    override fun connectPreferredLocation() {
        if (!running.get()) return
        val cv = connectVcRef.get() ?: return
        val device = deviceRef.get()
        val preferred = preferredLocationRef.get()
        if (preferred != null && device != null) {
            preferredLocationConnector.connect(preferred, device, cv)
            connectIssuedRef.set(true)
        }
    }

    override fun contractStatus(): StateFlow<UrnetworkSdkBridge.ContractStatusSnapshot> =
        contractStatusListener.status

    override fun connectionStatus(): String? {
        if (!running.get()) return null
        return refreshConnectionStatus(connectVcRef.get()) ?: connectionStatusRef.get()
    }

    override fun runtimeSnapshot(): UrnetworkSdkBridge.RuntimeSnapshot {
        if (!running.get()) return UrnetworkSdkBridge.RuntimeSnapshot()
        val cv = connectVcRef.get()
        val device = deviceRef.get()
        return UrnetworkSdkBridge.RuntimeSnapshot(
            connectionStatus = refreshConnectionStatus(cv) ?: connectionStatusRef.get(),
            peers = runCatching { cv?.grid?.windowCurrentSize ?: 0 }.getOrDefault(0),
            providerStateAdded = runCatching {
                device?.windowStatus?.providerStateAdded?.toLong() ?: 0L
            }.getOrDefault(0L),
            tunnelStarted = runCatching { device?.tunnelStarted ?: tunnelStartedRef.get() }
                .getOrDefault(tunnelStartedRef.get()),
            connectIssued = connectIssuedRef.get(),
        )
    }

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
        attachJwtRefreshListener(device, byClientJwt, "ensureDevice")
        applyDeviceFields(device, localState, DeviceInitMode.LOCATION_BROWSE)
        deviceRef.set(device)
        Log.i(TAG, "initDeviceForLocations: device ready for location browse - applyDeviceFields done")
        return true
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

    private fun persistConnectLocation(location: ConnectLocation) {
        val device = deviceRef.get()
        persistLocalConnectLocation(location)
        runCatching { device?.connectLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "device connectLocation threw: ${it.message}") }
        runCatching { device?.defaultLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "device defaultLocation threw: ${it.message}") }
    }

    private fun persistObservedConnectLocation(location: ConnectLocation) {
        persistLocalConnectLocation(location)
    }

    private fun persistLocalConnectLocation(location: ConnectLocation) {
        val device = deviceRef.get()
        val localState = runCatching { device?.networkSpace?.asyncLocalState?.localState }.getOrNull()
        runCatching { localState?.connectLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "persist connectLocation threw: ${it.message}") }
        runCatching { localState?.defaultLocation = location }
            .onFailure { PersistentLoggers.warn(TAG, "persist defaultLocation threw: ${it.message}") }
    }

    private fun ConnectLocation.isMeaningfulConnectLocation(): Boolean =
        runCatching {
            connectLocationId != null ||
                countryCode?.isNotBlank() == true ||
                region?.isNotBlank() == true ||
                city?.isNotBlank() == true ||
                name?.isNotBlank() == true
        }.getOrDefault(false)

    private inline fun guardedRun(label: String, block: () -> Unit) {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "$label skipped - bridge not running")
            return
        }
        runCatching(block).onFailure { PersistentLoggers.warn(TAG, "$label threw: ${it.message}") }
    }

    override fun setProvidePaused(paused: Boolean) = guardedRun("setProvidePaused($paused)") {
        deviceRef.get()?.providePaused = paused
        Log.i(TAG, "setProvidePaused paused=$paused OK")
    }

    override fun isProvidePaused(): Boolean {
        if (!running.get()) return true
        return runCatching { deviceRef.get()?.providePaused ?: true }.getOrDefault(true)
    }

    override fun setProvideControlMode(mode: UrnetworkProvideControlMode) =
        guardedRun("setProvideControlMode(${mode.rawValue})") {
            val device = deviceRef.get()
            device?.provideControlMode = mode.rawValue
            if (mode == UrnetworkProvideControlMode.ALWAYS) {
                device?.provideMode = Sdk.ProvideModePublic
                runCatching { device?.networkSpace?.asyncLocalState?.localState?.provideMode = Sdk.ProvideModePublic }
            }
            runCatching { device?.networkSpace?.asyncLocalState?.localState?.provideControlMode = mode.rawValue }
            Log.i(TAG, "setProvideControlMode mode=${mode.rawValue} OK")
        }

    override fun setProvideNetworkMode(mode: UrnetworkProvideNetworkMode) =
        guardedRun("setProvideNetworkMode(${mode.rawValue})") {
            val device = deviceRef.get()
            if (device == null) {
                Log.i(TAG, "setProvideNetworkMode mode=${mode.rawValue} skipped - device=null")
                return@guardedRun
            }
            device.provideNetworkMode = mode.rawValue
            runCatching { device.networkSpace?.asyncLocalState?.localState?.provideNetworkMode = mode.rawValue }
            Log.i(TAG, "setProvideNetworkMode mode=${mode.rawValue} OK")
        }

    override fun relayDiagnostics(): String {
        val device = deviceRef.get() ?: return "device=null"
        return buildString {
            append("running=").append(running.get())
            append(" provideEnabled=").append(runCatching { device.provideEnabled }.getOrNull())
            append(" providePaused=").append(runCatching { device.providePaused }.getOrNull())
            append(" tunnelStarted=").append(runCatching { device.tunnelStarted }.getOrNull())
            append(" provideMode=").append(runCatching { device.provideMode }.getOrNull())
            append(" provideControlMode=").append(runCatching { device.provideControlMode }.getOrNull())
            append(" provideNetworkMode=").append(runCatching { device.provideNetworkMode }.getOrNull())
            append(" connectEnabled=").append(runCatching { device.connectEnabled }.getOrNull())
            append(" offline=").append(runCatching { device.offline }.getOrNull())
            append(" unpaidBytes=").append(unpaidBytesRef.get())
        }
    }

    override fun applyPerformanceProfile(
        windowType: UrnetworkWindowType,
        fixedIpSize: Boolean,
        allowDirect: Boolean,
    ) {
        if (!running.get()) {
            PersistentLoggers.warn(TAG, "applyPerformanceProfile skipped - bridge not running")
            return
        }
        val device = deviceRef.get() ?: return
        if (windowType == UrnetworkWindowType.AUTO && allowDirect) {
            runCatching { device.performanceProfile = null }
                .onFailure {
                    PersistentLoggers.warn(TAG, "applyPerformanceProfile reset threw: ${it.message}")
                }
            Log.i(TAG, "applyPerformanceProfile reset - AUTO+allowDirect uses SDK defaults")
            return
        }
        runCatching {
            val profile = PerformanceProfile()
            profile.windowType = when (windowType) {
                UrnetworkWindowType.QUALITY -> Sdk.WindowTypeQuality
                UrnetworkWindowType.SPEED -> Sdk.WindowTypeSpeed
                UrnetworkWindowType.AUTO -> Sdk.WindowTypeQuality
            }
            val sizes = WindowSizeSettings()
            sizes.windowSizeMin = if (fixedIpSize) 1 else 2
            sizes.windowSizeMax = if (fixedIpSize) 1L else WINDOW_SIZE_MAX_EXPERIMENTAL
            profile.windowSize = sizes
            profile.allowDirect = allowDirect
            device.performanceProfile = profile
            Log.i(
                TAG,
                "applyPerformanceProfile windowType=${windowType.rawValue} fixedIp=$fixedIpSize " +
                    "allowDirect=$allowDirect OK",
            )
        }.onFailure {
            PersistentLoggers.warn(TAG, "applyPerformanceProfile threw: ${it.message}")
        }
    }

    override fun peerCount(): Int {
        if (!running.get()) return 0
        return runCatching { connectVcRef.get()?.grid?.windowCurrentSize ?: 0 }.getOrDefault(0)
    }

    private fun attachConnectionStatusListener(cv: ConnectViewController) {
        val generation = controllerGeneration.get()
        refreshConnectionStatus(cv)
        runCatching {
            val sub = cv.addConnectionStatusListener {
                bridgeScope.launch(Dispatchers.Main.immediate) {
                    if (controllerGeneration.get() == generation) refreshConnectionStatus(cv)
                }
            }
            connectionStatusSubRef.getAndSet(sub)?.also { stale ->
                runCatching { stale.close() }
                    .onFailure { PersistentLoggers.warn(TAG, "connectionStatus stale sub.close threw: ${it.message}") }
            }
            Log.i(TAG, "connectionStatus listener attached")
        }.onFailure {
            PersistentLoggers.warn(TAG, "addConnectionStatusListener threw: ${it.message}")
        }
    }

    private fun detachConnectionStatusListener() {
        connectionStatusSubRef.getAndSet(null)?.also { sub ->
            runCatching { sub.close() }
                .onFailure { PersistentLoggers.warn(TAG, "connectionStatus sub.close threw: ${it.message}") }
        }
        connectionStatusRef.set(null)
    }

    private fun attachSelectedLocationListener(cv: ConnectViewController) {
        val generation = controllerGeneration.get()
        refreshSelectedLocation(cv)
        runCatching {
            val sub = cv.addSelectedLocationListener {
                bridgeScope.launch(Dispatchers.Main.immediate) {
                    if (controllerGeneration.get() == generation) refreshSelectedLocation(cv)
                }
            }
            selectedLocationSubRef.getAndSet(sub)?.also { stale ->
                runCatching { stale.close() }
                    .onFailure { PersistentLoggers.warn(TAG, "selectedLocation stale sub.close threw: ${it.message}") }
            }
            Log.i(TAG, "selectedLocation listener attached")
        }.onFailure {
            PersistentLoggers.warn(TAG, "addSelectedLocationListener threw: ${it.message}")
        }
    }

    private fun detachSelectedLocationListener() {
        selectedLocationSubRef.getAndSet(null)?.also { sub ->
            runCatching { sub.close() }
                .onFailure { PersistentLoggers.warn(TAG, "selectedLocation sub.close threw: ${it.message}") }
        }
    }

    private fun attachJwtRefreshListener(
        device: DeviceLocal,
        currentJwt: String,
        source: String,
    ) {
        val generation = jwtRefreshGeneration.incrementAndGet()
        jwtRefreshValueRef.set(currentJwt)
        closeJwtRefreshListener(jwtRefreshSubRef.getAndSet(null))
        val sub = runCatching {
            device.addJwtRefreshListener { newJwt ->
                if (jwtRefreshGeneration.get() != generation) return@addJwtRefreshListener
                if (newJwt.isBlank()) return@addJwtRefreshListener
                val previous = jwtRefreshValueRef.getAndSet(newJwt)
                if (previous == newJwt) return@addJwtRefreshListener
                bridgeScope.launch(NonCancellable) {
                    jwtRefreshPersistMutex.withLock {
                        if (jwtRefreshGeneration.get() != generation || jwtRefreshValueRef.get() != newJwt) {
                            return@withLock
                        }
                        runCatching { configStore?.setByClientJwt(newJwt) }
                            .onFailure {
                                jwtRefreshValueRef.compareAndSet(newJwt, previous)
                                PersistentLoggers.warn(TAG, "$source: credential refresh persist threw: ${it.message}")
                            }
                    }
                }
            }
        }.getOrElse {
            PersistentLoggers.warn(TAG, "$source: credential refresh listener threw: ${it.message}")
            return
        }
        jwtRefreshSubRef.getAndSet(sub)?.also { previous -> runCatching { previous.close() } }
    }

    private fun invalidateJwtRefreshListener(): Sub? {
        jwtRefreshGeneration.incrementAndGet()
        return jwtRefreshSubRef.getAndSet(null)
    }

    private fun closeJwtRefreshListener(sub: Sub?) {
        sub?.also { owned ->
            runCatching { owned.close() }
                .onFailure { PersistentLoggers.warn(TAG, "credential refresh listener close threw: ${it.message}") }
        }
    }

    private fun refreshSelectedLocation(cv: ConnectViewController?) {
        val location = runCatching { cv?.selectedLocation }.getOrNull() ?: return
        if (location.isMeaningfulConnectLocation()) {
            persistObservedConnectLocation(location)
        }
    }

    private fun refreshConnectionStatus(cv: ConnectViewController?): String? {
        val status = runCatching { cv?.connectionStatus }.getOrNull()?.takeIf { it.isNotBlank() }
        connectionStatusRef.set(status)
        Log.i(TAG, "connectionStatus=${status ?: "<null>"}")
        return status
    }

    override fun unpaidByteCount(): Long = unpaidBytesRef.get()

    override fun fetchTransferStats() {
        if (!running.get()) return
        runCatching { walletVcRef.get()?.fetchTransferStats() }
            .onFailure { PersistentLoggers.warn(TAG, "fetchTransferStats threw: ${it.message}") }
    }

    @Suppress("LongMethod", "ReturnCount")
    override suspend fun fetchSubscriptionBalance(): UrnetworkSdkBridge.SubscriptionBalanceSnapshot? {
        val generation = controllerGeneration.get()
        if (!running.get()) return subscriptionBalanceRef.get()
        val device = deviceRef.get() ?: return null
        val api = runCatching { device.api }.getOrNull() ?: run {
            PersistentLoggers.warn(TAG, "device.api is null - cannot fetch subscription balance")
            return null
        }
        val snapshot = withTimeoutOrNull(SUBSCRIPTION_BALANCE_TIMEOUT_MS) {
            suspendCancellableCoroutine<UrnetworkSdkBridge.SubscriptionBalanceSnapshot?> { cont ->
                val resumed = AtomicBoolean(false)
                val callback = SubscriptionBalanceCallback { result, err ->
                    if (!resumed.compareAndSet(false, true)) return@SubscriptionBalanceCallback
                    if (generation != controllerGeneration.get() || !running.get()) {
                        cont.resume(null)
                        return@SubscriptionBalanceCallback
                    }
                    if (err != null || result == null) {
                        PersistentLoggers.warn(TAG, "subscriptionBalance err=${err?.message}")
                        cont.resume(null)
                        return@SubscriptionBalanceCallback
                    }
                    val balance = runCatching { result.balanceByteCount }.getOrDefault(0L)
                    val pending = runCatching { result.openTransferByteCount }.getOrDefault(0L)
                    val startBalance = runCatching { result.startBalanceByteCount }.getOrDefault(0L)
                    val sub = runCatching { result.currentSubscription }.getOrNull()
                    val plan = runCatching { sub?.plan }.getOrNull()
                    val store = runCatching { sub?.store }.getOrNull()
                    val used = startBalance - balance - pending
                    val startGb = startBalance / 1_000_000_000.0
                    if (startBalance > DOUBLE_QUOTA_THRESHOLD_BYTES) {
                        PersistentLoggers.warn(
                            TAG,
                            "subscriptionBalance startBalance=${"%.1f".format(startGb)}GB > " +
                                "${DOUBLE_QUOTA_THRESHOLD_BYTES / 1_000_000_000L}GB",
                        )
                    }
                    cont.resume(
                        UrnetworkSdkBridge.SubscriptionBalanceSnapshot(
                            balanceBytes = balance,
                            pendingBytes = pending,
                            startBalanceBytes = startBalance,
                            usedBytes = used,
                            plan = plan,
                            store = store,
                        ),
                    )
                }
                runCatching { api.subscriptionBalance(callback) }.onFailure { t ->
                    if (resumed.compareAndSet(false, true)) {
                        PersistentLoggers.warn(TAG, "subscriptionBalance threw: ${t.message}")
                        cont.resume(null)
                    }
                }
            }
        }
        return lifecycleMutex.withLock {
            if (generation != controllerGeneration.get() || !running.get()) return@withLock null
            if (snapshot != null) {
                subscriptionBalanceRef.set(snapshot)
                snapshot
            } else {
                val cached = subscriptionBalanceRef.get()
                PersistentLoggers.warn(TAG, "subscriptionBalance timeout/null - using cached=${cached != null}")
                cached
            }
        }
    }
    override suspend fun fetchAccountPoints() = apiHelper.fetchAccountPoints()
    override suspend fun fetchNetworkReliability() = apiHelper.fetchNetworkReliability()
    override suspend fun fetchReferralCount() = apiHelper.fetchReferralCount()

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
                val callback = IoLoopDoneCallback {
                    if (!ended.compareAndSet(false, true)) return@IoLoopDoneCallback
                    try {
                        PersistentLoggers.info(TAG, "IoLoop done - tunnel ended")
                        if (!deviceRef.compareAndSet(capturedDevice, null)) {
                            return@IoLoopDoneCallback closeDevice(capturedDevice)
                        }
                        val wasRunning = running.compareAndSet(true, false)
                        tunnelStartedRef.set(false)
                        connectIssuedRef.set(false)
                        closeDevice(capturedDevice)
                        if (wasRunning) {
                            PersistentLoggers.error(
                                TAG,
                                "IoLoop ended unexpectedly - Go runtime crash in URnetwork SDK",
                            )
                            runCatching { onIoLoopDied("io-loop-ended") }
                        }
                    } finally {
                        pendingLoopCompletion.decrementAndGet()
                    }
                }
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
        val jwtRefreshSub = invalidateJwtRefreshListener()
        withContext(Dispatchers.Main.immediate) {
            closeJwtRefreshListener(jwtRefreshSub)
            deviceRef.getAndSet(null)?.also { device ->
                runCatching { device.close() }.onFailure { cleanupUncertain.set(true) }
            }
        }
    }

    private companion object {
        const val TAG = "RealUrnetworkSdkBridge"
        const val SDK_INIT_TIMEOUT_MS = 30_000L
        const val STOP_TIMEOUT_MS = 3_000L
        const val RUNTIME_RELEASE_TIMEOUT_MS = 2_000L
        const val SUBSCRIPTION_BALANCE_TIMEOUT_MS = 10_000L
        const val DEFAULT_APP_VERSION = "0.0.2"
        const val WINDOW_SIZE_MAX_EXPERIMENTAL = 6L
        const val DOUBLE_QUOTA_THRESHOLD_BYTES = 50_000_000_000L

        fun bestAvailableConnectLocation(): ConnectLocation {
            val id = ConnectLocationId()
            id.bestAvailable = true
            val location = ConnectLocation()
            location.connectLocationId = id
            location.name = "Best Available"
            return location
        }
    }
}
