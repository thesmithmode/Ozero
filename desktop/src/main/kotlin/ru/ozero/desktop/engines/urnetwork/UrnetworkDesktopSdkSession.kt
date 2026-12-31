package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import com.sun.jna.ptr.PointerByReference
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.withCleanupFailure
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.settings.DesktopPreferencesStore

internal class UrnetworkDesktopSdkSession private constructor(
    private val nativeApi: UrnetworkNativeApi,
    private val bootstrap: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
    deviceHandle: Long,
    connectController: Long,
    private val packetBridge: UrnetworkPacketTunnelBridge,
    private val packetBridgeFailure: CompletableFuture<Throwable>,
    routeLease: AutoCloseable,
    private val expectedLocation: UrnetworkDesktopLocationChoice?,
    private val providePolicy: () -> Boolean,
    private val providePolicyIntervalMillis: Long,
    private val provideObservationTtlMillis: Long,
    private val sdkLease: AutoCloseable,
) : UrnetworkDesktopRuntimeSession {
    private val running = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private val nativeOwnershipLock = ReentrantLock()
    private var deviceHandle = deviceHandle
    private var connectController = connectController
    private var networkSpaceHandle = bootstrap.networkSpaceHandle
    private var managerHandle = bootstrap.managerHandle
    private val nativeClosedHandles = mutableSetOf<Long>()
    private var routeLease: AutoCloseable? = routeLease
    private var serviceReader: UrnetworkDesktopServiceReader? = null
    private val exit = CompletableFuture<Throwable>()
    private var providing = false
    private data class ProvideObservation(val permitted: Boolean, val expiresAt: Long, val revision: Long)
    private val observation = AtomicReference(ProvideObservation(false, 0L, -1L))
    private val policyMonitor = Thread(::observeProvidePolicy, "ozero-urnetwork-policy-monitor").apply {
        isDaemon = true
    }
    private val monitor = Thread(::monitorSession, "ozero-urnetwork-session-monitor").apply {
        isDaemon = true
    }
    private val preferenceObserver = DesktopPreferencesStore.observeChanges {
        LockSupport.unpark(monitor)
        LockSupport.unpark(policyMonitor)
    }

    internal fun startMonitoring() {
        policyMonitor.start()
        monitor.start()
    }

    override fun exitSignal(): CompletableFuture<Throwable> = exit

    override fun isReady(): Boolean {
        if (!nativeOwnershipLock.tryLock()) return false
        return try {
            running.get() &&
                !closed.get() &&
                packetBridge.isHealthy() &&
                hasConnectedProvider(nativeApi, connectController, expectedLocation)
        } finally {
            nativeOwnershipLock.unlock()
        }
    }

    @Synchronized
    override fun serviceSnapshot(query: String): UrnetworkDesktopServices? {
        if (!running.get() || closed.get()) return null
        val reader = serviceReader ?: UrnetworkDesktopServiceReader(
            nativeApi, deviceHandle, connectController,
        ) { handle, close -> closeNative(handle, close) }.also { serviceReader = it }
        return reader.read(query)
    }

    @Synchronized
    override fun close() {
        if (closed.get()) return
        running.set(false)
        preferenceObserver.close()
        policyMonitor.interrupt()
        monitor.interrupt()
        monitor.join(MONITOR_STOP_TIMEOUT_MILLIS)
        check(!monitor.isAlive) { "URnetwork session monitor did not stop" }

        nativeOwnershipLock.lock()
        try {
            closeOwnedResources()
        } finally {
            nativeOwnershipLock.unlock()
        }
    }

    private fun closeOwnedResources() {
        val provideFailure = if (deviceHandle != 0L && deviceHandle !in nativeClosedHandles) {
            runCatching { setUrnetworkProviding(nativeApi, deviceHandle, false) }.exceptionOrNull()
        } else {
            null
        }
        val bridgeCloseFailure = runCatching { packetBridge.close() }.exceptionOrNull()
        if (bridgeCloseFailure != null) {
            closed.set(false)
            throw IllegalStateException("URnetwork packet bridge cleanup failed", bridgeCloseFailure)
        }
        // Service controllers reference the device. Keep it owned if either
        // controller cannot be released so a later Stop can retry safely.
        serviceReader?.close()
        serviceReader = null
        var failure = closeNativeHandles()
        if (failure == null) {
            failure = runCatching {
                nativeApi.urnet_free_memory()
                routeLease?.close()
                routeLease = null
            }.exceptionOrNull()
        }
        if (provideFailure != null) failure = failure.withCleanupFailure(provideFailure)
        if (failure == null) {
            failure = runCatching { sdkLease.close() }.exceptionOrNull()
        }
        if (failure != null) throw IllegalStateException("URnetwork session cleanup failed", failure)
        closed.set(true)
    }

    private fun closeNativeHandles(): Throwable? {
        var failure: Throwable? = null
        if (connectController != 0L) {
            if (connectController !in nativeClosedHandles) {
                runCatching { nativeApi.urnet_connect_view_controller_disconnect(connectController) }
                    .onFailure { next -> failure = failure.withCleanupFailure(next) }
            }
            closeNative(connectController, nativeApi::urnet_connect_view_controller_close)
                .onSuccess { connectController = 0L }
                .onFailure { next -> failure = failure.withCleanupFailure(next) }
        }
        if (deviceHandle != 0L) {
            closeDevice(deviceHandle)
                .onSuccess { deviceHandle = 0L }
                .onFailure { next -> failure = failure.withCleanupFailure(next) }
        }
        if (managerHandle != 0L && managerHandle !in nativeClosedHandles) {
            runCatching { nativeApi.urnet_network_space_manager_set_active_network_space(managerHandle, 0L) }
                .onFailure { next -> failure = failure.withCleanupFailure(next) }
        }
        if (networkSpaceHandle != 0L) {
            closeNative(networkSpaceHandle, nativeApi::urnet_network_space_close)
                .onSuccess { networkSpaceHandle = 0L }
                .onFailure { next -> failure = failure.withCleanupFailure(next) }
        }
        if (managerHandle != 0L) {
            closeNative(managerHandle, nativeApi::urnet_network_space_manager_close)
                .onSuccess { managerHandle = 0L }
                .onFailure { next -> failure = failure.withCleanupFailure(next) }
        }
        return failure
    }

    private fun monitorSession() {
        while (running.get()) {
            try {
                val bridgeFailure = packetBridgeFailure.getNow(null)
                if (bridgeFailure != null) {
                    failSession(UrnetworkSessionFailure("URnetwork packet path failed", bridgeFailure))
                    return
                }
                if (!hasConnectedProvider(nativeApi, connectController, expectedLocation)) {
                    failSession(IOException("URnetwork connection ended unexpectedly"))
                    return
                }
                if (!updateProviding()) return
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(MONITOR_INTERVAL_MILLIS))
                if (Thread.interrupted()) return
            } catch (interrupted: InterruptedException) {
                failSession(interrupted)
                Thread.currentThread().interrupt()
                return
            } catch (failure: Throwable) {
                failSession(IOException("URnetwork session monitor failed", failure))
                return
            }
        }
    }

    private fun updateProviding(): Boolean {
        val latest = observation.get()
        val current = latest.permitted &&
            latest.revision != Long.MIN_VALUE &&
            System.nanoTime() - latest.expiresAt < 0
        val permitted = current && latest.revision == DesktopPreferencesStore.revision()
        if (!running.get()) return false
        if (permitted == providing) return true
        try {
            setUrnetworkProviding(nativeApi, deviceHandle, permitted)
            providing = permitted
            if (permitted && latest.revision != DesktopPreferencesStore.revision()) {
                setUrnetworkProviding(nativeApi, deviceHandle, false)
                providing = false
            }
        } catch (failure: Throwable) {
            failSession(IOException("URnetwork provide mode failed", failure))
            Thread({ runCatching { close() } }, "ozero-urnetwork-failed-cleanup").apply {
                isDaemon = true
                start()
            }
            return false
        }
        return true
    }

    private fun failSession(error: Throwable) {
        if (!running.compareAndSet(true, false)) return
        preferenceObserver.close()
        policyMonitor.interrupt()
        packetBridge.stopPumping()
        val disableFailure = runCatching { setUrnetworkProviding(nativeApi, deviceHandle, false) }.exceptionOrNull()
        if (disableFailure != null) {
            error.addSuppressed(UrnetworkSessionFailure("URnetwork provide mode failed", disableFailure))
            Thread({ runCatching { close() } }, "ozero-urnetwork-failed-cleanup").apply {
                isDaemon = true
                start()
            }
        }
        exit.complete(error)
    }

    private fun observeProvidePolicy() {
        while (running.get()) {
            val startedAt = System.nanoTime()
            val revision = DesktopPreferencesStore.revision()
            val permitted = try {
                providePolicy()
            } catch (_: Throwable) {
                false
            }
            if (!running.get()) return
            observation.set(
                ProvideObservation(
                    permitted, startedAt + TimeUnit.MILLISECONDS.toNanos(provideObservationTtlMillis), revision,
                ),
            )
            LockSupport.unpark(monitor)
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(providePolicyIntervalMillis))
            if (Thread.interrupted()) return
        }
    }

    private fun closeDevice(handle: Long): Result<Unit> =
        closeNative(handle, nativeApi::urnet_device_close, "URnetwork device handle release failed")

    private fun closeNative(
        handle: Long,
        close: (Long) -> Unit,
        releaseError: String = "URnetwork SDK handle release failed",
    ): Result<Unit> = runCatching {
        if (handle !in nativeClosedHandles) {
            close(handle)
            nativeClosedHandles += handle
        }
        check(nativeApi.urnet_release(handle) != 0.toByte()) { releaseError }
        nativeClosedHandles -= handle
    }

    companion object {
        private const val MONITOR_INTERVAL_MILLIS = 250L
        private const val MONITOR_STOP_TIMEOUT_MILLIS = 2_000L

        fun start(
            tunnel: PacketTunnelDevice,
            routeLease: AutoCloseable,
            storageDirectory: Path,
            appVersion: String,
            callerOwnsStartupResources: Boolean = false,
            performanceSettings: UrnetworkDesktopPerformanceSettings? = null,
            selectedLocation: UrnetworkDesktopLocationChoice? = null,
            controlPinsJson: String? = null,
            providePolicy: () -> Boolean = { false },
            providePolicyIntervalMillis: Long = 10_000L,
            provideObservationTtlMillis: Long = 15_000L,
            sdkLoader: (String) -> UrnetworkNativeLibrary.Loaded = UrnetworkNativeLibrary::load,
            credentialVault: UrnetworkCredentialVault = urnetworkCredentialVault(storageDirectory),
        ): UrnetworkDesktopSdkSession {
            var sdkLease: AutoCloseable? = null
            try {
                sdkLease = urNetworkSdkOwnership.acquireActive()
                return startSession(
                    tunnel, routeLease, storageDirectory, appVersion,
                    performanceSettings, selectedLocation, controlPinsJson, providePolicy, providePolicyIntervalMillis,
                    provideObservationTtlMillis, sdkLoader, credentialVault, sdkLease,
                )
            } catch (failure: Throwable) {
                val prior = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
                val cleanup = SequentialStartupCleanup(
                    listOfNotNull(prior, sdkLease) +
                        if (callerOwnsStartupResources) emptyList() else listOf(tunnel, routeLease),
                )
                try {
                    cleanup.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw UrnetworkStartupCleanupException(failure, cleanup)
                }
                throw failure
            }
        }

        private fun startSession(
            tunnel: PacketTunnelDevice,
            routeLease: AutoCloseable,
            storageDirectory: Path,
            appVersion: String,
            performanceSettings: UrnetworkDesktopPerformanceSettings?,
            selectedLocation: UrnetworkDesktopLocationChoice?,
            controlPinsJson: String?,
            providePolicy: () -> Boolean,
            providePolicyIntervalMillis: Long,
            provideObservationTtlMillis: Long,
            sdkLoader: (String) -> UrnetworkNativeLibrary.Loaded,
            credentialVault: UrnetworkCredentialVault,
            sdkLease: AutoCloseable,
        ): UrnetworkDesktopSdkSession {
            val loaded = sdkLoader(storageDirectory.toAbsolutePath().toString())
            val api = loaded.api
            val bootstrap = UrnetworkDesktopAuthBootstrapper(api, storageDirectory, appVersion, vault = credentialVault)
                .bootstrap(controlPinsJson)
            var device = 0L
            var controller = 0L
            var bridge: UrnetworkPacketTunnelBridge? = null
            try {
                val error = PointerByReference()
                val config = bootstrap.config
                device = api.urnet_new_device_local_with_defaults(
                    bootstrap.networkSpaceHandle,
                    config.clientJwtForRuntime(),
                    DEVICE_DESCRIPTION,
                    DEVICE_SPEC,
                    config.appVersionForRuntime(),
                    config.instanceIdForRuntime(),
                    0.toByte(),
                    error,
                )
                require(device != 0L) {
                    UrnetworkNativeLibrary.takeString(api, error.value)
                    "URnetwork device could not be created"
                }
                setUrnetworkProviding(api, device, false)
                performanceSettings?.let { applyUrnetworkDesktopPerformance(api, device, it) }
                controller = api.urnet_device_local_open_connect_view_controller(device)
                check(controller != 0L) { "URnetwork connection controller could not be opened" }
                val port = NativePacketBatchPort(api, device)
                // The caller retains the tunnel during startup. The bridge takes it only on success.
                val activeBridge = UrnetworkPacketTunnelBridge(tunnel, port, ownsTunnel = false)
                bridge = activeBridge
                // GetConnected means a destination was selected. A provider may still be pending.
                val providerReady = AtomicBoolean(false)
                val pumpFailure = activeBridge.start(providerReady::get)
                connectUrnetworkLocation(api, controller, selectedLocation)
                awaitUrnetworkProvider(api, controller, selectedLocation, activeBridge, pumpFailure)
                providerReady.set(true)
                val session = UrnetworkDesktopSdkSession(
                    api,
                    bootstrap,
                    device,
                    controller,
                    activeBridge,
                    pumpFailure,
                    routeLease,
                    selectedLocation,
                    providePolicy,
                    providePolicyIntervalMillis,
                    provideObservationTtlMillis,
                    sdkLease,
                )
                activeBridge.takeTunnelOwnership()
                session.startMonitoring()
                return session
            } catch (failure: Throwable) {
                val cleanup = startupCleanup(api, bootstrap, bridge, controller, device)
                throwAfterStartupCleanup(failure, cleanup)
            }
        }

        private fun throwAfterStartupCleanup(failure: Throwable, cleanup: AutoCloseable): Nothing {
            try {
                cleanup.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw UrnetworkStartupCleanupException(failure, cleanup)
            }
            throw failure
        }

        private fun startupCleanup(
            api: UrnetworkNativeApi,
            bootstrap: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
            bridge: UrnetworkPacketTunnelBridge?,
            controller: Long,
            device: Long,
        ): AutoCloseable {
            val resources = mutableListOf<AutoCloseable>()
            if (bridge != null) resources += bridge
            if (controller != 0L) {
                resources += AutoCloseable { api.urnet_connect_view_controller_disconnect(controller) }
                resources += NativeStartupHandle(api, controller, api::urnet_connect_view_controller_close)
            }
            if (device != 0L) resources += NativeStartupHandle(api, device, api::urnet_device_close)
            resources += AutoCloseable {
                api.urnet_network_space_manager_set_active_network_space(bootstrap.managerHandle, 0L)
            }
            resources += NativeStartupHandle(api, bootstrap.networkSpaceHandle, api::urnet_network_space_close)
            resources += NativeStartupHandle(api, bootstrap.managerHandle, api::urnet_network_space_manager_close)
            resources += AutoCloseable { api.urnet_free_memory() }
            return SequentialStartupCleanup(resources)
        }

        internal fun hasConnectedProvider(
            api: UrnetworkNativeApi,
            controller: Long,
            selectedLocation: UrnetworkDesktopLocationChoice?,
            starting: Boolean = false,
        ): Boolean {
            val status = UrnetworkNativeLibrary.takeString(
                api,
                api.urnet_connect_view_controller_get_connection_status(controller),
            )
            check(!starting || status != "CONNECT_FAILED") { "URnetwork could not establish a provider connection" }
            val linux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)
            if (!linux && status != "CONNECTED") return false
            if (linux && status != "CONNECTED" && status != "CONNECTING") return false
            if (api.urnet_connect_view_controller_get_connected(controller) == 0.toByte()) return false
            if (!linux) return true
            val expected = JSONObject()
            if (selectedLocation == null) {
                expected.put("best_available", true)
            } else {
                expected.put("location_id", selectedLocation.id)
            }
            return api.urnet_ozero_provider_ready(controller, expected.toString()) != 0.toByte()
        }

        private const val DEVICE_DESCRIPTION = "Ozero Desktop"
        private const val DEVICE_SPEC = "desktop-x86_64"
    }
}

private fun awaitUrnetworkProvider(
    api: UrnetworkNativeApi,
    controller: Long,
    selectedLocation: UrnetworkDesktopLocationChoice?,
    bridge: UrnetworkPacketTunnelBridge,
    pumpFailure: CompletableFuture<Throwable>,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45L)
    while (System.nanoTime() < deadline) {
        requireUrnetworkStartupNotInterrupted()
        pumpFailure.getNow(null)?.let { throw IllegalStateException("URnetwork packet path failed", it) }
        if (UrnetworkDesktopSdkSession.hasConnectedProvider(api, controller, selectedLocation, starting = true)) {
            requireUrnetworkSelectedLocation(api, controller, selectedLocation)
            check(bridge.isHealthy()) { "URnetwork packet bridge is not ready" }
            requireUrnetworkStartupNotInterrupted()
            return
        }
        Thread.sleep(100L)
    }
    throw TimeoutException("URnetwork provider readiness timed out after 45 seconds")
}

private fun requireUrnetworkStartupNotInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("URnetwork startup cancelled")
}

private fun setUrnetworkProviding(api: UrnetworkNativeApi, device: Long, enabled: Boolean) {
    check(api.urnet_ozero_set_providing(device, if (enabled) 1 else 0) != 0.toByte()) {
        "URnetwork provide mode could not be confirmed"
    }
}

/** Native close and release are separate operations and may need separate retries. */
internal class NativeStartupHandle(
    private val api: UrnetworkNativeApi,
    private val handle: Long,
    private val closeHandle: (Long) -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        if (!closed) {
            closeHandle(handle)
            closed = true
        }
        check(api.urnet_release(handle) != 0.toByte()) { "URnetwork SDK handle release failed" }
    }
}

/** Stop at the first failure so dependent native resources remain valid for a retry. */
internal class SequentialStartupCleanup(resources: List<AutoCloseable>) : AutoCloseable {
    private val pending = ArrayDeque(resources)

    @Synchronized
    override fun close() {
        while (pending.isNotEmpty()) {
            pending.first().close()
            pending.removeFirst()
        }
    }
}

private class NativePacketBatchPort(
    private val nativeApi: UrnetworkNativeApi,
    private val deviceHandle: Long,
) : UrnetworkPacketBatchPort {
    override fun send(batch: ByteArray): Int {
        Memory(batch.size.toLong()).use { memory ->
            memory.write(0, batch, 0, batch.size)
            val accepted = nativeApi.urnet_device_local_send_packet_batch(deviceHandle, memory, batch.size)
            return accepted.toInt()
        }
    }

    override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable {
        val callback = UrnetworkNativeApi.PacketBatchCallback { _, pointer, length ->
            if (pointer == null || length !in 1..MAX_BATCH_BYTES) return@PacketBatchCallback
            runCatching { onBatch(pointer.getByteArray(0, length)) }
        }
        val handle = nativeApi.urnet_device_local_add_receive_packet_batch(deviceHandle, callback, null)
        check(handle != 0L) { "URnetwork packet callback registration failed" }
        return CallbackSubscription(nativeApi, handle, callback)
    }

    companion object {
        private const val MAX_BATCH_BYTES = 4 * 1024 * 1024
    }
}

private class CallbackSubscription(
    private val nativeApi: UrnetworkNativeApi,
    private val handle: Long,
    @Suppress("unused") private val callback: UrnetworkNativeApi.PacketBatchCallback,
) : AutoCloseable {
    private var unsubscribed = false
    private var released = false

    @Synchronized
    override fun close() {
        if (released) return
        if (!unsubscribed) {
            nativeApi.urnet_sub_close(handle)
            unsubscribed = true
        }
        check(nativeApi.urnet_release(handle) != 0.toByte()) { "URnetwork packet callback cleanup failed" }
        released = true
    }
}
