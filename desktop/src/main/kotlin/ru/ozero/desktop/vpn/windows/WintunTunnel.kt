package ru.ozero.desktop.vpn.windows

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.PacketTunnelProvider
import ru.ozero.desktop.vpn.core.TunnelOptions
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Configuration for a Wintun adapter and its packet session. */
data class WintunConfig(
    val adapterName: String = "Ozero",
    val tunnelType: String = "Ozero VPN",
    val packetRingCapacity: Long = DEFAULT_PACKET_RING_CAPACITY,
    /** Requested interface MTU; OS configuration is applied by [WindowsTunnelConfigurator]. */
    val mtu: Int = TunnelOptions.DEFAULT_MTU,
) {
    init {
        require(adapterName.isNotBlank() && adapterName.length <= 128 && '\u0000' !in adapterName) {
            "Adapter name must contain 1 to 128 non-NUL characters"
        }
        require(tunnelType.isNotBlank() && tunnelType.length <= 128 && '\u0000' !in tunnelType) {
            "Tunnel type must contain 1 to 128 non-NUL characters"
        }
        require(mtu in TunnelOptions.MIN_MTU..TunnelOptions.MAX_MTU) { "MTU is outside the supported range" }
        require(packetRingCapacity in MIN_PACKET_RING_CAPACITY..MAX_PACKET_RING_CAPACITY) {
            "Wintun packet ring capacity is outside the supported range"
        }
        require(packetRingCapacity and (packetRingCapacity - 1) == 0L) {
            "Wintun packet ring capacity must be a power of two"
        }
    }

    companion object {
        const val DEFAULT_PACKET_RING_CAPACITY = 0x400000L
        const val MIN_PACKET_RING_CAPACITY = 0x200000L
        const val MAX_PACKET_RING_CAPACITY = 0x4000000L
        const val MAX_IP_PACKET_SIZE = 65_535
    }
}

/**
 * Owns a Wintun adapter and packet session. This is only the OS packet-device boundary:
 * callers still must configure addresses/routes/DNS and connect a real engine data plane.
 */
class WintunTunnel internal constructor(
    private val api: WintunApi,
    private val adapter: Pointer,
    private val session: Pointer,
    val config: WintunConfig,
    private val retryCleanup: Boolean = false,
) : PacketTunnelDevice {
    override val name: String get() = config.adapterName
    private val closed = AtomicBoolean(false)
    private val apiLock = ReentrantReadWriteLock()
    private var sessionEnded = false
    private var adapterClosed = false
    private var libraryClosed = false

    /** Return the next packet without waiting, or null when the receive ring is empty. */
    override fun readPacket(): ByteArray? = apiLock.read {
        checkOpen()
        api.receive(session)
    }

    /** Wait for a receive event. Returns false on timeout; true means readPacket may have data. */
    fun awaitPacket(timeout: Duration): Boolean = apiLock.read {
        checkOpen()
        require(!timeout.isNegative) { "Timeout cannot be negative" }
        api.awaitPacket(session, timeout.toMillis().coerceAtMost(UINT32_MAX.toLong()).toInt())
    }

    /** Send one IP packet through the Wintun ring. */
    override fun writePacket(packet: ByteArray) = apiLock.read {
        checkOpen()
        require(packet.isNotEmpty() && packet.size <= WintunConfig.MAX_IP_PACKET_SIZE) {
            "Packet size ${packet.size} is outside the IPv4/IPv6 packet range"
        }
        api.send(session, packet)
    }

    /** OS index derived from this adapter handle, not from an independently resolved name. */
    internal fun interfaceIndex(): Int = apiLock.read {
        checkOpen()
        api.interfaceIndex(adapter)
    }

    override fun close() {
        apiLock.write {
            if (retryCleanup) {
                closeRetryably()
                return@write
            }
            if (!closed.compareAndSet(false, true)) return@write
            var failure: Throwable? = null
            fun attempt(action: () -> Unit) {
                try {
                    action()
                } catch (cleanupFailure: Throwable) {
                    val primary = failure
                    if (primary == null) {
                        failure = cleanupFailure
                    } else {
                        primary.addSuppressed(cleanupFailure)
                    }
                }
            }
            attempt { api.endSession(session) }
            attempt { api.closeAdapter(adapter) }
            attempt { api.close() }
            failure?.let { throw it }
        }
    }

    private fun closeRetryably() {
        // Retire the session immediately, even when a later native cleanup step fails.
        closed.set(true)
        if (!sessionEnded) {
            api.endSession(session)
            sessionEnded = true
        }
        if (!adapterClosed) {
            api.closeAdapter(adapter)
            adapterClosed = true
        }
        if (!libraryClosed) {
            api.close()
            libraryClosed = true
        }
    }

    private fun checkOpen() = check(!closed.get()) { "Wintun session is closed" }

    companion object {
        private const val UINT32_MAX = 0xFFFF_FFFFL
        private const val ERROR_NOT_FOUND = 1168

        /** The service must never attach its packet session to an existing named adapter. */
        internal fun createExclusive(dllPath: Path, config: WintunConfig): WintunTunnel = createExclusive(
            dllPath,
            config,
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
            { JnaWintunApi.load(it) },
        )

        internal fun createExclusive(
            dllPath: Path,
            config: WintunConfig,
            isWindows: Boolean,
            load: (Path) -> WintunApi,
        ): WintunTunnel {
            check(isWindows) { "Wintun is available only on Windows" }
            require(Files.isRegularFile(dllPath)) { "The service-owned Wintun runtime is unavailable" }
            val api = load(dllPath)
            var adapter: Pointer? = null
            try {
                adapter = api.openAdapter(config.adapterName)
                requireMissingAdapter(api, adapter)
                adapter = createAdapter(api, config)
                val session = api.startSession(adapter, config.packetRingCapacity)
                    ?: throw api.failure("Unable to start the service-owned Wintun session")
                return WintunTunnel(api, adapter, session, config, retryCleanup = true)
            } catch (failure: Throwable) {
                val cleanup = RetryableWintunAdapterCleanup(api, adapter)
                try {
                    cleanup.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw WintunStartupCleanupException(failure, cleanup)
                }
                throw failure
            }
        }

        private fun requireMissingAdapter(api: WintunApi, adapter: Pointer?) {
            if (adapter != null) throw WintunException("A Wintun adapter already uses the requested name")
            val lookupFailure = api.failure("Wintun adapter lookup failed")
            if (lookupFailure.windowsError != ERROR_NOT_FOUND) throw lookupFailure
        }

        private fun createAdapter(api: WintunApi, config: WintunConfig): Pointer =
            api.createAdapter(config.adapterName, config.tunnelType)
                ?: throw api.failure("Unable to create the service-owned Wintun adapter")

        /**
         * Open or create an adapter and start a packet session. Requires a matching, signed
         * wintun.dll beside the app or at [dllPath]. Adapter creation may require elevation.
         */
        fun open(dllPath: Path, config: WintunConfig = WintunConfig()): WintunTunnel =
            open(
                dllPath,
                config,
                System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
                { JnaWintunApi.load(it) },
            )

        internal fun open(
            dllPath: Path,
            config: WintunConfig,
            isWindows: Boolean,
            load: (Path) -> WintunApi,
        ): WintunTunnel {
            check(isWindows) {
                "Wintun is available only on Windows"
            }
            require(Files.isRegularFile(dllPath)) {
                "Wintun runtime not found at $dllPath. Install the signed Wintun runtime for this architecture."
            }

            val api = load(dllPath)
            var adapter: Pointer? = null
            var session: Pointer? = null
            try {
                val activeAdapter = api.openAdapter(config.adapterName)
                    ?: api.createAdapter(config.adapterName, config.tunnelType)
                    ?: throw api.failure("Unable to open or create Wintun adapter '${config.adapterName}'")
                adapter = activeAdapter
                val activeSession = api.startSession(activeAdapter, config.packetRingCapacity)
                    ?: throw api.failure("Unable to start Wintun packet session")
                session = activeSession
                return WintunTunnel(api, activeAdapter, activeSession, config)
            } catch (failure: Throwable) {
                session?.let { runCatching { api.endSession(it) } }
                adapter?.let { runCatching { api.closeAdapter(it) } }
                api.close()
                throw failure
            }
        }
    }
}

private class RetryableWintunAdapterCleanup(
    private val api: WintunApi,
    private var adapter: Pointer?,
) : AutoCloseable {
    private var apiClosed = false

    @Synchronized
    override fun close() {
        adapter?.let {
            api.closeAdapter(it)
            adapter = null
        }
        if (!apiClosed) {
            api.close()
            apiClosed = true
        }
    }
}

/** Holds the persistent adapter identity while a separate sing-box process owns its packet session. */
class WintunAdapterLease private constructor(
    private val api: WintunApi,
    private val adapter: Pointer,
    private val mutex: AutoCloseable,
) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        try {
            // A handle returned by WintunCreateAdapter owns the adapter until it is closed.
            api.closeAdapter(adapter)
            closed = true
        } finally {
            if (closed) {
                api.close()
                mutex.close()
            }
        }
    }

    companion object {
        /** Creates or opens the Ozero-owned adapter without starting a competing packet session. */
        fun openOrCreate(dllPath: Path, adapterName: String, tunnelType: String = "Ozero VPN"): WintunAdapterLease {
            return openOrCreate(
                adapterName,
                tunnelType,
                System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
                { WintunAdapterMutex.acquire() },
            ) { JnaWintunApi.load(dllPath) }
        }

        internal fun openOrCreate(
            adapterName: String,
            tunnelType: String,
            isWindows: Boolean,
            acquireMutex: () -> AutoCloseable,
            load: () -> WintunApi,
        ): WintunAdapterLease {
            check(isWindows) {
                "Wintun is available only on Windows"
            }
            require(adapterName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
                "Wintun adapter name must use the reserved Ozero prefix"
            }
            val mutex = acquireMutex()
            val api = try {
                load()
            } catch (failure: Throwable) {
                mutex.close()
                throw failure
            }
            val adapter = try {
                api.openAdapter(adapterName) ?: api.createAdapter(adapterName, tunnelType)
                    ?: throw api.failure("Unable to open or create Wintun adapter '$adapterName'")
            } catch (failure: Throwable) {
                api.close()
                mutex.close()
                throw failure
            }
            return WintunAdapterLease(api, adapter, mutex)
        }
    }
}

internal class WintunAdapterMutex private constructor(
    private val kernel32: WindowsLibraryCalls,
    private val handle: Pointer,
) : AutoCloseable {
    override fun close() {
        runCatching { kernel32.int("ReleaseMutex", handle) }
        runCatching { kernel32.int("CloseHandle", handle) }
    }

    companion object {
        fun acquire(
            kernel32: WindowsLibraryCalls = JnaWindowsLibrary(WindowsSystemLibraries.kernel32),
        ): WintunAdapterMutex {
            val name = WString("Local\\Ozero.PolicyTun.Singbox.v1")
            val handle = kernel32.pointer("CreateMutexW", Pointer.NULL, 0, name)
                ?: throw IllegalStateException("Could not create the Ozero policy TUN ownership mutex.")
            try {
                when (kernel32.int("WaitForSingleObject", handle, 0)) {
                    WAIT_OBJECT_0, WAIT_ABANDONED -> return WintunAdapterMutex(kernel32, handle)
                    else -> throw IllegalStateException("Another Ozero policy TUN session owns the Wintun adapter.")
                }
            } catch (failure: Throwable) {
                runCatching { kernel32.int("CloseHandle", handle) }.onFailure(failure::addSuppressed)
                throw failure
            }
        }

        private const val WAIT_OBJECT_0 = 0
        private const val WAIT_ABANDONED = 0x80
    }
}

/** Applies Windows interface configuration around the Wintun packet device. */
interface WindowsTunnelConfigurator {
    /** Apply interface addresses, routes, DNS, and MTU for [options]. */
    fun configure(options: TunnelOptions)

    /** Restore the interface state changed by [configure]. */
    fun cleanup(options: TunnelOptions)
}

/**
 * Windows provider for the common packet-tunnel API. Wintun itself only supplies packet I/O;
 * a configurator must apply IP addresses, routes, DNS, and MTU before those settings are used.
 */
class WintunTunnelProvider(
    private val dllPath: Path,
    private val configurator: WindowsTunnelConfigurator? = null,
) : PacketTunnelProvider {
    override fun open(options: TunnelOptions): PacketTunnelDevice {
        validateNetworkOptions(options)
        val requiresOsConfiguration =
            options.mtu != TunnelOptions.DEFAULT_MTU ||
                options.addresses.isNotEmpty() ||
                options.routes.isNotEmpty() ||
                options.dnsServers.isNotEmpty()
        if (requiresOsConfiguration && configurator == null) {
            throw WintunException(
                "Wintun packet I/O is available, but MTU/IP/routes/DNS require a WindowsTunnelConfigurator",
            )
        }

        val tunnel = WintunTunnel.open(
            dllPath = dllPath,
            config = WintunConfig(adapterName = options.name, mtu = options.mtu),
        )
        return configureWindowsTunnel(tunnel, options, configurator)
    }

    private fun validateNetworkOptions(options: TunnelOptions) {
        options.addresses.forEach { validateCidr(it, "address") }
        options.routes.forEach { validateCidr(it, "route") }
        options.dnsServers.forEach { requireLiteralIp(it, "DNS server") }
    }

    private fun validateCidr(value: String, label: String) {
        val pieces = value.split('/')
        require(pieces.size == 2) { "$label must be in CIDR notation" }
        val bits = when {
            isIpv4(pieces[0]) -> 32
            isIpv6(pieces[0]) -> 128
            else -> throw IllegalArgumentException("$label must contain a numeric IPv4 or IPv6 address")
        }
        val prefix = pieces[1].toIntOrNull()
        require(prefix != null && prefix in 0..bits) { "$label prefix length must be between 0 and $bits" }
    }

    private fun requireLiteralIp(value: String, label: String) {
        require(isIpv4(value) || isIpv6(value)) { "$label must be a numeric IPv4 or IPv6 address" }
    }

    private fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 &&
            parts.all { part ->
                part.isNotEmpty() &&
                    part.all { it in '0'..'9' } &&
                    (part == "0" || !part.startsWith('0')) &&
                    part.toIntOrNull()?.let { it in 0..255 } == true
            }
    }

    private fun isIpv6(value: String): Boolean {
        if (!value.contains(':') || value.contains('%') || value.contains(":::")) return false
        if (value.startsWith(':') && !value.startsWith("::")) return false
        if (value.endsWith(':') && !value.endsWith("::")) return false
        val compression = value.indexOf("::")
        if (compression != value.lastIndexOf("::")) return false
        val normalized = if ('.' in value) {
            val separator = value.lastIndexOf(':')
            val ipv4Tail = value.substring(separator + 1)
            if (separator < 0 || !isIpv4(ipv4Tail)) return false
            value.substring(0, separator + 1) + "0:0"
        } else {
            value
        }
        val groups = normalized.split(':').filter(String::isNotEmpty)
        val hasInvalidGroup = groups.any { group ->
            group.length > 4 ||
                group.any { character ->
                    character !in '0'..'9' && character.lowercaseChar() !in 'a'..'f'
                }
        }
        if (hasInvalidGroup) {
            return false
        }
        return if (compression >= 0) groups.size < 8 else groups.size == 8
    }
}

internal fun configureWindowsTunnel(
    tunnel: PacketTunnelDevice,
    options: TunnelOptions,
    configurator: WindowsTunnelConfigurator?,
): PacketTunnelDevice {
    val configured = ConfiguredWindowsTunnel(tunnel, options, configurator)
    try {
        configurator?.configure(options)
    } catch (failure: Throwable) {
        try {
            configured.close()
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
            throw WintunStartupCleanupException(failure, configured)
        }
        throw failure
    }
    return configured
}

class WintunStartupCleanupException(
    cause: Throwable,
    val pendingCleanup: AutoCloseable,
) : IllegalStateException("Windows TUN startup failed and interface cleanup must be retried", cause)

internal class ConfiguredWindowsTunnel(
    private val delegate: PacketTunnelDevice,
    private val options: TunnelOptions,
    private val configurator: WindowsTunnelConfigurator?,
) : PacketTunnelDevice {
    private var configurationCleaned = configurator == null
    private var deviceClosed = false
    private var closed = false
    override val name: String get() = delegate.name

    override fun readPacket(): ByteArray? = delegate.readPacket()
    override fun writePacket(packet: ByteArray) = delegate.writePacket(packet)

    @Synchronized
    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        if (!configurationCleaned) {
            try {
                configurator?.cleanup(options)
                configurationCleaned = true
            } catch (cleanupFailure: Throwable) {
                failure = cleanupFailure
            }
        }
        if (!deviceClosed) {
            try {
                delegate.close()
                deviceClosed = true
            } catch (deviceFailure: Throwable) {
                if (failure == null) failure = deviceFailure else failure.addSuppressed(deviceFailure)
            }
        }
        if (failure != null) throw failure
        closed = true
    }
}

internal interface WintunApi : AutoCloseable {
    fun openAdapter(name: String): Pointer?
    fun createAdapter(name: String, type: String): Pointer?
    fun startSession(adapter: Pointer, capacity: Long): Pointer?
    fun interfaceIndex(adapter: Pointer): Int = throw UnsupportedOperationException("Wintun index unavailable")
    fun receive(session: Pointer): ByteArray?
    fun send(session: Pointer, bytes: ByteArray)
    fun awaitPacket(session: Pointer, timeoutMs: Int): Boolean
    fun endSession(session: Pointer)
    fun closeAdapter(adapter: Pointer)
    fun failure(message: String): WintunException
    override fun close()
}

internal class JnaWintunApi(
    private val resolve: (String) -> Function,
    kernel: (String) -> Function,
    private val convertLuidToIndex: (Pointer, Pointer) -> Int = { luid, index ->
        WindowsSystemLibraries.iphlpapi.getFunction("ConvertInterfaceLuidToIndex", Function.ALT_CONVENTION)
            .invokeInt(arrayOf(luid, index))
    },
    private val nativeLastError: () -> Int = Native::getLastError,
    private val releaseLibrary: () -> Unit,
) : WintunApi {
    private val closeAdapterFn = fn("WintunCloseAdapter")
    private val endSessionFn = fn("WintunEndSession")
    private val getReadEventFn = fn("WintunGetReadWaitEvent")
    private val receiveFn = fn("WintunReceivePacket")
    private val releaseReceiveFn = fn("WintunReleaseReceivePacket")
    private val allocateSendFn = fn("WintunAllocateSendPacket")
    private val sendFn = fn("WintunSendPacket")
    private val startSessionFn = fn("WintunStartSession")
    private val openAdapterFn = fn("WintunOpenAdapter")
    private val createAdapterFn = fn("WintunCreateAdapter")
    private val getAdapterLuidFn = fn("WintunGetAdapterLUID")
    private val waitForSingleObjectFn = kernel("WaitForSingleObject")

    override fun openAdapter(name: String): Pointer? = openAdapterFn.invokePointer(arrayOf(WString(name)))

    override fun createAdapter(name: String, type: String): Pointer? =
        createAdapterFn.invokePointer(arrayOf(WString(name), WString(type), Pointer.NULL))

    override fun startSession(adapter: Pointer, capacity: Long): Pointer? =
        startSessionFn.invokePointer(arrayOf(adapter, capacity.toInt()))

    override fun interfaceIndex(adapter: Pointer): Int = Memory(8).use { luid ->
        Memory(4).use { index ->
            luid.clear()
            index.clear()
            getAdapterLuidFn.invokeVoid(arrayOf(adapter, luid))
            val status = convertLuidToIndex(luid, index)
            if (status != 0 || index.getInt(0) <= 0) {
                throw WintunException("Could not resolve the service-owned Wintun interface index", status)
            }
            index.getInt(0)
        }
    }

    override fun receive(session: Pointer): ByteArray? = Memory(Int.SIZE_BYTES.toLong()).use { size ->
        size.clear()
        val packet = receiveFn.invokePointer(arrayOf(session, size)) ?: run {
            val error = lastError()
            if (error == ERROR_NO_MORE_ITEMS) return null
            throw WintunException("WintunReceivePacket failed (Windows error $error)", error)
        }
        try {
            val packetSize = size.getInt(0).toLong() and 0xFFFF_FFFFL
            if (packetSize !in 1..WintunConfig.MAX_IP_PACKET_SIZE.toLong()) {
                throw WintunException("Wintun returned invalid packet size $packetSize")
            }
            return ByteArray(packetSize.toInt()).also { packet.read(0, it, 0, it.size) }
        } finally {
            releaseReceiveFn.invokeVoid(arrayOf(session, packet))
        }
    }

    override fun send(session: Pointer, bytes: ByteArray) {
        val packet = allocateSendFn.invokePointer(arrayOf(session, bytes.size)) ?: run {
            val error = lastError()
            throw WintunException("WintunAllocateSendPacket failed (Windows error $error)", error)
        }
        packet.write(0, bytes, 0, bytes.size)
        sendFn.invokeVoid(arrayOf(session, packet))
    }

    override fun awaitPacket(session: Pointer, timeoutMs: Int): Boolean {
        val event = getReadEventFn.invokePointer(arrayOf(session))
            ?: throw WintunException("WintunGetReadWaitEvent returned a null event handle")
        return when (waitForSingleObjectFn.invokeInt(arrayOf(event, timeoutMs))) {
            WAIT_OBJECT_0 -> true
            WAIT_TIMEOUT -> false
            else -> {
                val error = lastError()
                throw WintunException("WaitForSingleObject failed (Windows error $error)", error)
            }
        }
    }

    override fun endSession(session: Pointer) = endSessionFn.invokeVoid(arrayOf(session))
    override fun closeAdapter(adapter: Pointer) = closeAdapterFn.invokeVoid(arrayOf(adapter))

    override fun failure(message: String): WintunException {
        val error = lastError()
        val hint = if (error ==
            ERROR_ACCESS_DENIED
        ) {
            "; adapter creation requires the installed Windows VPN service"
        } else {
            ""
        }
        return WintunException("$message (Windows error $error)$hint", error)
    }

    private fun lastError(): Int = nativeLastError()
    private fun fn(name: String): Function = try {
        resolve(name)
    } catch (e: UnsatisfiedLinkError) {
        throw WintunException("The loaded Wintun DLL does not export $name", cause = e)
    }

    override fun close() = releaseLibrary()

    companion object {
        private const val ERROR_ACCESS_DENIED = 5
        private const val ERROR_NO_MORE_ITEMS = 259
        private const val WAIT_OBJECT_0 = 0
        private const val WAIT_TIMEOUT = 258

        fun load(path: Path): WintunApi {
            val library = try {
                NativeLibrary.getInstance(path.toAbsolutePath().toString())
            } catch (e: UnsatisfiedLinkError) {
                throw WintunException(
                    "Cannot load Wintun runtime at $path; verify DLL signature and x64 architecture",
                    cause = e,
                )
            }
            return try {
                JnaWintunApi(
                    resolve = { library.getFunction(it, Function.ALT_CONVENTION) },
                    kernel = { WindowsSystemLibraries.kernel32.getFunction(it, Function.ALT_CONVENTION) },
                    releaseLibrary = library::close,
                )
            } catch (failure: Throwable) {
                runCatching { library.close() }
                throw failure
            }
        }
    }
}

class WintunException(
    message: String,
    val windowsError: Int? = null,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
