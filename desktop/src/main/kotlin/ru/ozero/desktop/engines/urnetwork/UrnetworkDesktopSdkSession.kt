package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import com.sun.jna.ptr.PointerByReference
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.withCleanupFailure
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

internal class UrnetworkDesktopSdkSession(
    private val nativeApi: UrnetworkNativeApi,
    private val bootstrap: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
    deviceHandle: Long,
    connectController: Long,
    private val packetBridge: UrnetworkPacketTunnelBridge,
    private val packetBridgeFailure: CompletableFuture<Throwable>,
    routeLease: AutoCloseable,
    private val expectedLocation: UrnetworkDesktopLocationChoice?,
) : UrnetworkDesktopRuntimeSession {
    private val running = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private var deviceHandle = deviceHandle
    private var connectController = connectController
    private var networkSpaceHandle = bootstrap.networkSpaceHandle
    private var managerHandle = bootstrap.managerHandle
    private val nativeClosedHandles = mutableSetOf<Long>()
    private var routeLease: AutoCloseable? = routeLease
    private var serviceReader: UrnetworkDesktopServiceReader? = null
    private val exit = CompletableFuture<Throwable>()
    private val monitor = Thread(::monitorSession, "ozero-urnetwork-session-monitor").apply {
        isDaemon = true
        start()
    }

    override fun exitSignal(): CompletableFuture<Throwable> = exit

    override fun isReady(): Boolean =
        running.get() &&
            !closed.get() &&
            packetBridge.isHealthy() &&
            hasConnectedProvider(nativeApi, connectController, expectedLocation)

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
        monitor.interrupt()
        monitor.join(MONITOR_STOP_TIMEOUT_MILLIS)
        check(!monitor.isAlive) { "URnetwork session monitor did not stop" }

        val bridgeCloseFailure = runCatching { packetBridge.close() }.exceptionOrNull()
        if (bridgeCloseFailure != null) {
            closed.set(false)
            throw IllegalStateException("URnetwork packet bridge cleanup failed", bridgeCloseFailure)
        }
        // Service controllers reference the device. Keep it owned if either
        // controller cannot be released so a later Stop can retry safely.
        serviceReader?.close()
        serviceReader = null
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
        if (failure == null) {
            runCatching { nativeApi.urnet_free_memory() }
                .onFailure { failure = it }
        }
        if (failure == null) {
            runCatching { routeLease?.close() }
                .onSuccess { routeLease = null }
                .onFailure { failure = it }
        }
        if (failure == null) closed.set(true)
        if (failure != null) throw IllegalStateException("URnetwork session cleanup failed", failure)
    }

    private enum class ProviderState { READY, NO_ACTIVE_POINT, DISCONNECTED }

    private fun monitorSession() {
        var missingSnapshots = 0
        while (running.get()) {
            try {
                val bridgeFailure = packetBridgeFailure.getNow(null)
                if (bridgeFailure != null) {
                    failSession(bridgeFailure)
                    return
                }
                // Reconciliation can briefly remove the last active point. Only tolerate
                // this for an already-open session, never for startup or a new HTTPS proof.
                when (providerState(nativeApi, connectController, expectedLocation)) {
                    ProviderState.READY -> missingSnapshots = 0
                    ProviderState.NO_ACTIVE_POINT -> missingSnapshots++
                    ProviderState.DISCONNECTED -> missingSnapshots = MAX_MISSING_SNAPSHOTS
                }
                if (missingSnapshots >= MAX_MISSING_SNAPSHOTS) {
                    failSession(IOException("URnetwork connection ended unexpectedly"))
                    return
                }
                Thread.sleep(MONITOR_INTERVAL_MILLIS)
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

    private fun failSession(error: Throwable) {
        if (!running.compareAndSet(true, false)) return
        packetBridge.stopPumping()
        exit.complete(error)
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
        private const val MAX_MISSING_SNAPSHOTS = 4
        private const val MONITOR_INTERVAL_MILLIS = 250L
        private const val MONITOR_STOP_TIMEOUT_MILLIS = 2_000L

        fun start(
            tunnel: PacketTunnelDevice,
            routeLease: AutoCloseable,
            storageDirectory: Path,
            appVersion: String,
            termsAccepted: Boolean,
            callerOwnsStartupResources: Boolean = false,
            performanceSettings: UrnetworkDesktopPerformanceSettings? = null,
            selectedLocation: UrnetworkDesktopLocationChoice? = null,
            controlPinsJson: String? = null,
            sdkLoader: (String) -> UrnetworkNativeLibrary.Loaded = UrnetworkNativeLibrary::load,
        ): UrnetworkDesktopSdkSession {
            require(termsAccepted) { "URnetwork terms must be accepted before loading the SDK" }
            try {
                return startSession(
                    tunnel, routeLease, storageDirectory, appVersion, termsAccepted,
                    performanceSettings, selectedLocation, controlPinsJson, sdkLoader,
                )
            } catch (failure: Throwable) {
                if (callerOwnsStartupResources) throw failure
                val prior = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
                val cleanup = SequentialStartupCleanup(listOfNotNull(prior, tunnel, routeLease))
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
            termsAccepted: Boolean,
            performanceSettings: UrnetworkDesktopPerformanceSettings?,
            selectedLocation: UrnetworkDesktopLocationChoice?,
            controlPinsJson: String?,
            sdkLoader: (String) -> UrnetworkNativeLibrary.Loaded,
        ): UrnetworkDesktopSdkSession {
            require(termsAccepted) { "URnetwork terms must be accepted before loading the SDK" }
            val loaded = sdkLoader(storageDirectory.toAbsolutePath().toString())
            val api = loaded.api
            val bootstrap = UrnetworkDesktopAuthBootstrapper(api, storageDirectory, appVersion)
                .bootstrap(termsAccepted, controlPinsJson)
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
                )
                activeBridge.takeTunnelOwnership()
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
        ): Boolean = providerState(api, controller, selectedLocation, starting) == ProviderState.READY

        private fun providerState(
            api: UrnetworkNativeApi,
            controller: Long,
            selectedLocation: UrnetworkDesktopLocationChoice?,
            starting: Boolean = false,
        ): ProviderState {
            val status = UrnetworkNativeLibrary.takeString(
                api,
                api.urnet_connect_view_controller_get_connection_status(controller),
            )
            check(!starting || status != "CONNECT_FAILED") { "URnetwork could not establish a provider connection" }
            val linux = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)
            if (status != "CONNECTED" && !(linux && status == "CONNECTING")) return ProviderState.DISCONNECTED
            if (api.urnet_connect_view_controller_get_connected(controller) == 0.toByte()) {
                return ProviderState.DISCONNECTED
            }
            if (!linux) return ProviderState.READY
            val expected = JSONObject()
            if (selectedLocation == null) {
                expected.put("best_available", true)
            } else {
                expected.put("location_id", selectedLocation.id)
            }
            return if (api.urnet_ozero_provider_ready(controller, expected.toString()) != 0.toByte()) {
                ProviderState.READY
            } else {
                ProviderState.NO_ACTIVE_POINT
            }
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
