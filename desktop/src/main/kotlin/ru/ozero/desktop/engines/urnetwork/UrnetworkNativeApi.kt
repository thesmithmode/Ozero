package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet
import java.util.Locale
import ru.ozero.desktop.settings.DesktopExecutableWorkspace

// JNA entry points mirror the pinned C symbols; snake_case names are part of that ABI.
@Suppress("ktlint:standard:function-naming", "FunctionNaming")
internal interface UrnetworkNativeApi :
    Library,
    UrnetworkNativeBootstrapApi,
    UrnetworkNativeTunnelApi,
    UrnetworkNativeServiceApi {
    fun urnet_abi_version(): Int
    fun urnet_version(): Pointer?
    fun urnet_free_string(value: Pointer?)
    fun urnet_set_log_dir(path: String, error: PointerByReference): Byte
    fun urnet_release(handle: Long): Byte
    fun urnet_free_memory()

    fun interface AuthCallback : Callback {
        fun invoke(userData: Pointer?, resultJson: String?, error: String?)
    }

    fun interface TransferStatsCallback : Callback {
        fun invoke(userData: Pointer?, resultJson: String?, error: String?)
    }

    fun interface PacketBatchCallback : Callback {
        fun invoke(userData: Pointer?, bytes: Pointer?, length: Int)
    }
}

@Suppress("ktlint:standard:function-naming", "FunctionNaming")
internal interface UrnetworkNativeBootstrapApi {
    fun urnet_new_network_space_manager(storagePath: String): Long
    fun urnet_ozero_new_pinned_network_space_manager(storagePath: String, pinsJson: String): Long
    fun urnet_network_space_manager_update_network_space_values(
        manager: Long,
        keyJson: String,
        valuesJson: String,
    ): Long
    fun urnet_network_space_manager_set_active_network_space(manager: Long, space: Long)
    fun urnet_network_space_manager_close(manager: Long)
    fun urnet_ozero_set_control_pins(space: Long, pinsJson: String): Byte
    fun urnet_network_space_get_api(space: Long): Long
    fun urnet_network_space_close(space: Long)
    fun urnet_new_id(): Pointer?
    fun urnet_api_auth_wallet_challenge(
        api: Long, argsJson: String, callback: UrnetworkNativeApi.AuthCallback, userData: Pointer?,
    )
    fun urnet_api_auth_login(
        api: Long, argsJson: String, callback: UrnetworkNativeApi.AuthCallback, userData: Pointer?,
    )
    fun urnet_api_network_create(
        api: Long, argsJson: String, callback: UrnetworkNativeApi.AuthCallback, userData: Pointer?,
    )
    fun urnet_api_set_by_jwt(api: Long, byJwt: String)
    fun urnet_api_auth_network_client(
        api: Long, argsJson: String, callback: UrnetworkNativeApi.AuthCallback, userData: Pointer?,
    )
    fun urnet_ozero_registration_endpoint(api: Long, error: PointerByReference): Pointer?
    fun urnet_ozero_register_client(
        api: Long, argsJson: String, timeoutMillis: Long, error: PointerByReference,
    ): Pointer?
}

@Suppress("ktlint:standard:function-naming", "FunctionNaming")
internal interface UrnetworkNativeTunnelApi {
    fun urnet_new_device_local_with_defaults(
        space: Long,
        clientJwt: String,
        deviceDescription: String,
        deviceSpec: String,
        appVersion: String,
        instanceId: String,
        enableRpc: Byte,
        error: PointerByReference,
    ): Long
    fun urnet_device_local_open_connect_view_controller(device: Long): Long
    fun urnet_connect_view_controller_connect_best_available(controller: Long)
    fun urnet_connect_view_controller_connect(controller: Long, locationJson: String)
    fun urnet_connect_view_controller_get_selected_location(controller: Long): Pointer?
    fun urnet_connect_view_controller_get_connected(controller: Long): Byte
    fun urnet_connect_view_controller_get_connection_status(controller: Long): Pointer?
    fun urnet_ozero_provider_ready(controller: Long, expectedJson: String): Byte
    fun urnet_ozero_set_providing(device: Long, enabled: Byte): Byte
    fun urnet_connect_view_controller_disconnect(controller: Long)
    fun urnet_connect_view_controller_close(controller: Long)
    fun urnet_device_local_add_receive_packet_batch(
        device: Long,
        callback: UrnetworkNativeApi.PacketBatchCallback,
        userData: Pointer?,
    ): Long
    fun urnet_device_local_send_packet_batch(device: Long, bytes: Pointer, length: Int): Long
    fun urnet_sub_close(subscription: Long)
    fun urnet_device_close(device: Long)
}

@Suppress("ktlint:standard:function-naming", "FunctionNaming")
internal interface UrnetworkNativeServiceApi {
    fun urnet_default_performance_profile(): Pointer?
    fun urnet_device_get_api(device: Long): Long
    fun urnet_api_get_transfer_stats(
        api: Long, callback: UrnetworkNativeApi.TransferStatsCallback, userData: Pointer?,
    )
    fun urnet_device_get_performance_profile(device: Long): Pointer?
    fun urnet_device_set_performance_profile(device: Long, profileJson: String)
    fun urnet_device_local_open_locations_view_controller(device: Long): Long
    fun urnet_locations_view_controller_filter_locations(controller: Long, query: String)
    fun urnet_locations_view_controller_get_filtered_location_state(controller: Long): Pointer?
    fun urnet_locations_view_controller_get_filtered_locations(controller: Long): Pointer?
    fun urnet_device_local_close_locations_view_controller(device: Long, controller: Long)
    fun urnet_device_local_open_subscription_balance_view_controller(device: Long): Long
    fun urnet_subscription_balance_view_controller_start(controller: Long)
    fun urnet_subscription_balance_view_controller_get_is_loaded(controller: Long): Byte
    fun urnet_subscription_balance_view_controller_get_last_fetch_error(controller: Long): Pointer?
    fun urnet_subscription_balance_view_controller_get_subscription_balance_result(controller: Long): Pointer?
    fun urnet_subscription_balance_view_controller_close(controller: Long)
}

internal object UrnetworkNativeLibrary {
    private const val ABI_VERSION = 2
    private const val MAX_LIBRARY_BYTES = 512L * 1024 * 1024
    private val loadLock = Any()

    @Volatile
    private var loaded: Loaded? = null

    fun load(storagePath: String): Loaded = loaded ?: synchronized(loadLock) {
        loaded ?: loadOnce(storagePath).also { loaded = it }
    }

    internal fun loadOnce(
        storagePath: String,
        target: Target = target(),
        openResource: (String) -> InputStream? = UrnetworkNativeLibrary::class.java::getResourceAsStream,
        bind: (Path) -> UrnetworkNativeApi = {
            Native.load(it.toAbsolutePath().toString(), UrnetworkNativeApi::class.java)
        },
    ): Loaded {
        val workspace = createPrivateDirectory()
        val libraryPath = workspace.resolve(target.fileName)
        try {
            copyResource(target.resource, libraryPath, openResource = openResource)
            workspace.toFile().deleteOnExit()
            libraryPath.toFile().deleteOnExit()
            val api = bind(libraryPath)
            check(api.urnet_abi_version() == ABI_VERSION) { "URnetwork SDK ABI is incompatible" }
            check(runCatching { api.urnet_ozero_set_providing(0L, 0) == 0.toByte() }.getOrDefault(false)) {
                "URnetwork SDK provide ABI is incompatible"
            }
            if (target.fileName == "libURnetworkSdk.so") {
                val compatible = runCatching { api.urnet_ozero_provider_ready(0L, "{}") == 0.toByte() }
                    .getOrDefault(false)
                check(compatible) { "URnetwork SDK provider readiness ABI is incompatible" }
            }
            Files.createDirectories(java.nio.file.Path.of(storagePath))
            setPrivateDirectoryPermissions(java.nio.file.Path.of(storagePath))
            val logError = PointerByReference()
            check(api.urnet_set_log_dir(storagePath, logError) != 0.toByte()) {
                val detail = takeString(api, logError.value)
                "URnetwork SDK log initialization failed${if (detail == null) "" else ": $detail"}"
            }
            return Loaded(api, api.urnet_version()?.let { takeString(api, it) }.orEmpty())
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(libraryPath) }
            runCatching { Files.deleteIfExists(workspace) }
            throw failure
        }
    }

    private fun target(): Target {
        return target(System.getProperty("os.name").orEmpty(), System.getProperty("os.arch").orEmpty())
    }

    internal fun target(osName: String, architecture: String): Target {
        val os = osName.lowercase(Locale.ROOT)
        val arch = architecture.lowercase(Locale.ROOT)
        require(arch in setOf("amd64", "x86_64", "x64")) { "URnetwork desktop supports x86_64 only" }
        return when {
            os.startsWith("linux") -> Target(
                "/native/urnetwork-sdk/linux-x86_64/libURnetworkSdk.so",
                "libURnetworkSdk.so",
            )
            os.startsWith("windows") -> Target(
                "/native/urnetwork-sdk/windows-x86_64/URnetworkSdk.dll",
                "URnetworkSdk.dll",
            )
            else -> throw UnsupportedOperationException("URnetwork desktop supports Windows and Linux x86_64 only")
        }
    }

    internal fun copyResource(
        resource: String,
        destination: java.nio.file.Path,
        maxBytes: Long = MAX_LIBRARY_BYTES,
        openResource: (String) -> java.io.InputStream? = { path ->
            UrnetworkNativeLibrary::class.java.getResourceAsStream(path)
        },
    ) {
        val stream = openResource(resource)
            ?: throw IOException("The pinned URnetwork SDK runtime is missing from this desktop package")
        stream.use { input ->
            Files.newOutputStream(destination).use { output ->
                val bytes = copyBounded(input, output, maxBytes)
                if (bytes == 0L) throw IOException("URnetwork SDK runtime is empty")
            }
        }
    }

    private fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var bytes = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            bytes += count
            if (bytes > maxBytes) throw IOException("URnetwork SDK runtime exceeds the size limit")
            output.write(buffer, 0, count)
        }
        return bytes
    }

    private fun createPrivateDirectory(): Path = DesktopExecutableWorkspace.create("ozero-urnetwork-sdk-")

    private fun setPrivateDirectoryPermissions(directory: java.nio.file.Path) {
        try {
            Files.setPosixFilePermissions(
                directory,
                EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        } catch (_: UnsupportedOperationException) {
            Unit
        }
    }

    internal fun takeString(api: UrnetworkNativeApi, pointer: Pointer?): String? {
        if (pointer == null) return null
        return try {
            pointer.getString(0, "UTF-8")
        } finally {
            api.urnet_free_string(pointer)
        }
    }

    data class Loaded(val api: UrnetworkNativeApi, val version: String)
    internal data class Target(val resource: String, val fileName: String)
}
