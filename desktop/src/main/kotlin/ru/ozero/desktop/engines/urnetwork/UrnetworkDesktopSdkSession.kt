package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.sun.jna.ptr.PointerByReference
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

internal class UrnetworkDesktopSdkSession private constructor(
    private val nativeApi: UrnetworkNativeApi,
    private val bootstrap: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
    deviceHandle: Long,
    connectController: Long,
    private val packetBridge: UrnetworkPacketTunnelBridge,
    private val packetBridgeFailure: CompletableFuture<Throwable>,
    routeLease: AutoCloseable,
) : UrnetworkDesktopRuntimeSession {
    private val running = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private var deviceHandle = deviceHandle
    private var connectController = connectController
    private var networkSpaceHandle = bootstrap.networkSpaceHandle
    private var managerHandle = bootstrap.managerHandle
    private var routeLease: AutoCloseable? = routeLease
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
            hasConnectedProvider(nativeApi, connectController)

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
        var failure: Throwable? = null
        if (connectController != 0L) {
            runCatching { nativeApi.urnet_connect_view_controller_disconnect(connectController) }
                .onFailure { next -> if (failure == null) failure = next else failure?.addSuppressed(next) }
            closeNative(connectController, nativeApi::urnet_connect_view_controller_close)
                .onSuccess { connectController = 0L }
                .onFailure { next -> if (failure == null) failure = next else failure?.addSuppressed(next) }
        }
        if (deviceHandle != 0L) {
            closeDevice(deviceHandle)
                .onSuccess { deviceHandle = 0L }
                .onFailure { next -> if (failure == null) failure = next else failure?.addSuppressed(next) }
        }
        if (managerHandle != 0L) {
            runCatching { nativeApi.urnet_network_space_manager_set_active_network_space(managerHandle, 0L) }
                .onFailure { next -> if (failure == null) failure = next else failure?.addSuppressed(next) }
        }
        if (networkSpaceHandle != 0L) {
            closeNative(networkSpaceHandle, nativeApi::urnet_network_space_close)
                .onSuccess { networkSpaceHandle = 0L }
                .onFailure { next -> if (failure == null) failure = next else failure?.addSuppressed(next) }
        }
        if (managerHandle != 0L) {
            closeNative(managerHandle, nativeApi::urnet_network_space_manager_close)
                .onSuccess { managerHandle = 0L }
                .onFailure { next -> if (failure == null) failure = next else failure?.addSuppressed(next) }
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

    private fun monitorSession() {
        while (running.get()) {
            try {
                val bridgeFailure = packetBridgeFailure.getNow(null)
                if (bridgeFailure != null) {
                    failSession(bridgeFailure)
                    return
                }
                if (!hasConnectedProvider(nativeApi, connectController)) {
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

    private fun closeDevice(handle: Long): Result<Unit> = runCatching {
        nativeApi.urnet_device_close(handle)
        check(nativeApi.urnet_release(handle) != 0.toByte()) { "URnetwork device handle release failed" }
    }

    private fun closeNative(handle: Long, close: (Long) -> Unit): Result<Unit> = runCatching {
        close(handle)
        check(nativeApi.urnet_release(handle) != 0.toByte()) { "URnetwork SDK handle release failed" }
    }

    companion object {
        private const val START_TIMEOUT_SECONDS = 45L
        private const val MONITOR_INTERVAL_MILLIS = 250L
        private const val MONITOR_STOP_TIMEOUT_MILLIS = 2_000L

        fun start(
            tunnel: PacketTunnelDevice,
            routeLease: AutoCloseable,
            storageDirectory: Path,
            appVersion: String,
            termsAccepted: Boolean,
        ): UrnetworkDesktopSdkSession {
            require(termsAccepted) { "URnetwork terms must be accepted before loading the SDK" }
            val loaded = UrnetworkNativeLibrary.load(storageDirectory.toAbsolutePath().toString())
            val api = loaded.api
            val bootstrap = UrnetworkDesktopAuthBootstrapper(api, storageDirectory, appVersion)
                .bootstrap(termsAccepted)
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
                    val detail = UrnetworkNativeLibrary.takeString(api, error.value)
                    if (detail ==
                        null
                    ) {
                        "URnetwork device could not be created"
                    } else {
                        "URnetwork device could not be created: $detail"
                    }
                }
                controller = api.urnet_device_local_open_connect_view_controller(device)
                check(controller != 0L) { "URnetwork connection controller could not be opened" }
                val port = NativePacketBatchPort(api, device)
                val activeBridge = UrnetworkPacketTunnelBridge(tunnel, port)
                bridge = activeBridge
                // GetConnected means a destination was selected. A provider may still be pending.
                val providerReady = AtomicBoolean(false)
                val pumpFailure = activeBridge.start(providerReady::get)
                api.urnet_connect_view_controller_connect_best_available(controller)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_TIMEOUT_SECONDS)
                while (System.nanoTime() < deadline) {
                    pumpFailure.getNow(null)?.let { throw IllegalStateException("URnetwork packet path failed", it) }
                    if (hasConnectedProvider(api, controller, starting = true)) {
                        check(activeBridge.isHealthy()) { "URnetwork packet bridge is not ready" }
                        providerReady.set(true)
                        return UrnetworkDesktopSdkSession(
                            api,
                            bootstrap,
                            device,
                            controller,
                            activeBridge,
                            pumpFailure,
                            routeLease,
                        )
                    }
                    Thread.sleep(START_POLL_INTERVAL_MILLIS)
                }
                throw IllegalStateException("URnetwork did not establish an authenticated connection")
            } catch (failure: Throwable) {
                if (bridge == null) {
                    runCatching { tunnel.close() }.onFailure(failure::addSuppressed)
                } else {
                    runCatching { bridge?.close() }.onFailure(failure::addSuppressed)
                }
                if (controller != 0L) {
                    runCatching { api.urnet_connect_view_controller_disconnect(controller) }
                    runCatching {
                        api.urnet_connect_view_controller_close(controller)
                        api.urnet_release(controller)
                    }
                }
                if (device != 0L) {
                    runCatching {
                        api.urnet_device_close(device)
                        api.urnet_release(device)
                    }
                }
                runCatching {
                    api.urnet_network_space_close(bootstrap.networkSpaceHandle)
                    api.urnet_release(bootstrap.networkSpaceHandle)
                }
                runCatching {
                    api.urnet_network_space_manager_close(bootstrap.managerHandle)
                    api.urnet_release(bootstrap.managerHandle)
                }
                throw failure
            }
        }

        private fun hasConnectedProvider(
            api: UrnetworkNativeApi,
            controller: Long,
            starting: Boolean = false,
        ): Boolean {
            val status = UrnetworkNativeLibrary.takeString(
                api,
                api.urnet_connect_view_controller_get_connection_status(controller),
            )
            check(!starting || status != "CONNECT_FAILED") { "URnetwork could not establish a provider connection" }
            return status == "CONNECTED" && api.urnet_connect_view_controller_get_connected(controller) != 0.toByte()
        }

        private const val DEVICE_DESCRIPTION = "Ozero Desktop"
        private const val DEVICE_SPEC = "desktop-x86_64"
        private const val START_POLL_INTERVAL_MILLIS = 100L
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
