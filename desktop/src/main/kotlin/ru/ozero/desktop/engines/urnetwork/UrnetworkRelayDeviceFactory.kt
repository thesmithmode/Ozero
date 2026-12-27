package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.ptr.PointerByReference
import java.nio.file.Path

internal class UrnetworkRelayDeviceFactory(
    private val storageDirectory: Path,
    private val appVersion: String,
    private val loader: (String) -> UrnetworkNativeLibrary.Loaded = UrnetworkNativeLibrary::load,
    private val bootstrap: (UrnetworkNativeApi, Path, String) -> UrnetworkDesktopAuthBootstrapper.BootstrapResult =
        { api, path, version -> UrnetworkDesktopAuthBootstrapper(api, path, version).bootstrap() },
) {
    fun open(): UrnetworkRelayDevice {
        val api = loader(storageDirectory.toAbsolutePath().toString()).api
        val identity = bootstrap(api, storageDirectory, appVersion)
        var device = 0L
        try {
            val config = identity.config
            val error = PointerByReference()
            device = api.urnet_new_device_local_with_defaults(
                identity.networkSpaceHandle, config.clientJwtForRuntime(), "Ozero Desktop", "desktop-x86_64",
                config.appVersionForRuntime(), config.instanceIdForRuntime(), 0.toByte(), error,
            )
            if (device == 0L) {
                UrnetworkNativeLibrary.takeString(api, error.value)
                error("URnetwork relay device could not be created")
            }
            val cleanup = cleanup(api, identity, device)
            val handle = device
            return object : UrnetworkRelayDevice {
                override fun setProviding(enabled: Boolean) {
                    check(api.urnet_ozero_set_providing(handle, if (enabled) 1 else 0) != 0.toByte())
                }
                override fun close() = cleanup.close()
            }.also { it.setProviding(false) }
        } catch (failure: Throwable) {
            val cleanup = cleanup(api, identity, device)
            try {
                cleanup.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw UrnetworkStartupCleanupException(failure, cleanup)
            }
            throw failure
        }
    }

    private fun cleanup(
        api: UrnetworkNativeApi,
        identity: UrnetworkDesktopAuthBootstrapper.BootstrapResult,
        device: Long,
    ): AutoCloseable {
        var deviceClosed = false
        var provideFailure: Throwable? = null
        val deviceCleanup = NativeStartupHandle(api, device) { handle ->
            api.urnet_device_close(handle)
            deviceClosed = true
        }
        val cleanup = SequentialStartupCleanup(
            buildList {
                if (device != 0L) {
                    add(
                        AutoCloseable {
                            if (!deviceClosed) {
                                runCatching { check(api.urnet_ozero_set_providing(device, 0) != 0.toByte()) }
                                    .onFailure { if (provideFailure == null) provideFailure = it }
                            }
                            deviceCleanup.close()
                        },
                    )
                }
                add(
                    AutoCloseable {
                        api.urnet_network_space_manager_set_active_network_space(identity.managerHandle, 0L)
                    },
                )
                add(NativeStartupHandle(api, identity.networkSpaceHandle, api::urnet_network_space_close))
                add(NativeStartupHandle(api, identity.managerHandle, api::urnet_network_space_manager_close))
                add(AutoCloseable { api.urnet_free_memory() })
            },
        )
        return object : AutoCloseable {
            @Synchronized
            override fun close() {
                cleanup.close()
                val failure = provideFailure
                provideFailure = null
                if (failure != null) throw failure
            }
        }
    }
}
