package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.EnumSet
import java.util.Locale
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver
import ru.ozero.desktop.vpn.routing.LinuxHelperLease
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WintunException
import ru.ozero.desktop.vpn.windows.WintunTunnelProvider
import ru.ozero.desktop.vpn.windows.WindowsTunnelConfigurator
import ru.ozero.desktop.vpn.windows.WintunStartupCleanupException
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput
import ru.ozero.desktop.vpn.linux.LinuxTunDevice

internal class UrnetworkDesktopHostAdapter(
    private val storageDirectory: Path,
    private val appVersion: String,
    private val routeConfigurator: RouteConfigurator = if (isLinux()) {
        LinuxRouteConfigurator()
    } else {
        PlatformRouteConfigurator()
    },
    private val tunnelFactory: UrnetworkTunnelFactory = UrnetworkTunnelFactory(::openPlatformTunnel),
    private val routePlanFactory: (String, Boolean) -> RoutePlan = ::createRoutePlan,
    private val endpointResolver: ((String) -> List<String>)? = null,
    private val performanceSettings: () -> UrnetworkDesktopPerformanceSettings? = { null },
    private val selectedLocation: () -> UrnetworkDesktopLocationChoice? = { null },
) {
    fun start(termsAccepted: Boolean): UrnetworkDesktopSdkSession {
        require(termsAccepted) { "URnetwork terms must be accepted before connecting" }
        val performance = performanceSettings()
        val location = selectedLocation()
        val linux = isLinux()
        var tunLease: AutoCloseable? = null
        var tunnel: ManagedUrnetworkTunnel? = null
        var routeLease: AutoCloseable? = null
        try {
            if (linux) {
                val linuxRoutes = routeConfigurator as? LinuxRouteConfigurator
                    ?: throw RouteConfigurationException("Linux URnetwork requires the privileged TUN lease helper")
                tunLease = linuxRoutes.createUrnetworkTunLease(URNETWORK_TUN_ADDRESSES, URNETWORK_MTU)
            }
            tunnel = tunnelFactory.open()
            routeLease = routeConfigurator.activate(routePlanFactory(tunnel.name, linux))
            return UrnetworkDesktopSdkSession.start(
                tunnel = tunnel,
                routeLease = CompositeRouteLease(routeLease, tunLease),
                storageDirectory = storageDirectory,
                appVersion = appVersion,
                termsAccepted = termsAccepted,
                callerOwnsStartupResources = true,
                performanceSettings = performance,
                selectedLocation = location,
            )
        } catch (failure: Throwable) {
            val pendingRoutes = routeLease ?: (failure as? RouteConfigurationException)?.pendingCleanup
            val routeAndTunCleanup = pendingRoutes?.let { CompositeRouteLease(it, tunLease) } ?: tunLease
            val priorCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
            val cleanup = when {
                // No tunnel was acquired. The independent Linux helper lease can be released
                // even if the tunnel factory still has partial resources to clean up.
                tunnel == null && priorCleanup != null ->
                    SequentialStartupCleanup(listOfNotNull(tunLease, priorCleanup))
                priorCleanup == null -> RetryableUrnetworkStartupCleanup(listOfNotNull(tunnel, routeAndTunCleanup))
                else -> SequentialStartupCleanup(listOfNotNull(priorCleanup, tunnel, routeAndTunCleanup))
            }
            try {
                cleanup.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw UrnetworkStartupCleanupException(failure, cleanup)
            }
            throw ((failure as? UrnetworkStartupCleanupException)?.cause ?: failure)
        }
    }

    fun prepareEgressTarget(
        termsAccepted: Boolean,
        ipv6Enabled: Boolean = true,
        policyGroupId: String? = null,
    ): UrnetworkDesktopEgressTarget {
        require(termsAccepted) { "URnetwork terms must be accepted before connecting" }
        val performance = performanceSettings()
        val location = selectedLocation()
        val linux = isLinux()
        var tunLease: AutoCloseable? = null
        var tunnel: ManagedUrnetworkTunnel? = null
        try {
            if (linux) {
                val linuxRoutes = routeConfigurator as? LinuxRouteConfigurator
                    ?: throw RouteConfigurationException("Linux URnetwork requires the privileged TUN lease helper")
                tunLease = linuxRoutes.createUrnetworkTunLease(URNETWORK_TUN_ADDRESSES, URNETWORK_MTU, policyGroupId)
            }
            val activeTunnel = tunnelFactory.open()
            tunnel = activeTunnel
            val metadata = createEgressMetadata(
                activeTunnel.name,
                if (endpointResolver == null) {
                    resolveControlPlaneEndpoints(ipv6Enabled)
                } else {
                    resolveControlPlaneEndpoints(ipv6Enabled, endpointResolver)
                },
                (tunLease as? LinuxHelperLease)?.leaseId,
            )
            val preparedTunLease = tunLease
            return UrnetworkDesktopEgressTarget(
                metadata = metadata,
                tunnel = activeTunnel,
                tunLease = preparedTunLease,
            ) { activeTunnel, activeTunLease ->
                UrnetworkDesktopSdkSession.start(
                    tunnel = activeTunnel,
                    routeLease = CompositeRouteLease(null, activeTunLease),
                    storageDirectory = storageDirectory,
                    appVersion = appVersion,
                    termsAccepted = termsAccepted,
                    callerOwnsStartupResources = true,
                    performanceSettings = performance,
                    selectedLocation = location,
                    controlPinsJson = if (linux) controlPlanePinsJson(metadata.controlPlaneEndpoints) else null,
                )
            }
        } catch (failure: Throwable) {
            val priorCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
            // The helper may allocate its exact TUN lease before rejecting READY.
            // Assignment to tunLease has not happened if createUrnetworkTunLease throws.
            val retainedTunLease = tunLease ?: (failure as? RouteConfigurationException)?.pendingCleanup
            val cleanup = RetryableUrnetworkStartupCleanup(listOfNotNull(tunnel, priorCleanup, retainedTunLease))
            try {
                cleanup.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw UrnetworkStartupCleanupException(failure, cleanup)
            }
            throw ((failure as? UrnetworkStartupCleanupException)?.cause ?: failure)
        }
    }

    companion object {
        private val REQUIRED_CONTROL_PLANE_HOSTS = listOf(
            "api.bringyour.com",
            "connect.bringyour.com",
        )
        private val OPTIONAL_CONTROL_PLANE_HOSTS = listOf(
            "api.ur.network",
            "api-v4.ur.network",
            "api-v6.ur.network",
            "connect.ur.network",
            "connect-v4.ur.network",
            "connect-v6.ur.network",
            "extender.ur.network",
            "gossip.ur.network",
            "alt.bringyour.com",
            "api-v4.bringyour.com",
            "api-v6.bringyour.com",
            "connect-v4.bringyour.com",
            "connect-v6.bringyour.com",
            "extender.bringyour.com",
            "gossip.bringyour.com",
            "ur.io",
            "bringyour.com",
        )

        private fun isLinux(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)

        fun isSupportedPlatform(): Boolean {
            val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
            return (os.startsWith("linux") || os.startsWith("windows")) && arch in setOf("amd64", "x86_64", "x64")
        }

        fun createRoutePlan(
            interfaceName: String,
            linux: Boolean = isLinux(),
        ): RoutePlan = createRoutePlan(interfaceName, linux, UpstreamBypassResolver())

        internal fun createRoutePlan(
            interfaceName: String,
            linux: Boolean,
            resolver: UpstreamBypassResolver,
        ): RoutePlan {
            val bypassRoutes = resolver.resolve(REQUIRED_CONTROL_PLANE_HOSTS, OPTIONAL_CONTROL_PLANE_HOSTS)
            return RoutePlan(
                interfaceName = interfaceName,
                addresses = URNETWORK_TUN_ADDRESSES,
                mtu = URNETWORK_MTU,
                fwmark = if (linux) 438 else null,
                tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
                bypassRoutes = bypassRoutes,
                externalTunnel = linux,
            )
        }

        internal fun createEgressMetadata(
            interfaceName: String,
            controlPlaneEndpoints: List<UrnetworkControlPlaneEndpoint>,
            parentHelperLeaseId: String? = null,
        ): UrnetworkDesktopEgressMetadata = UrnetworkDesktopEgressMetadata(
            interfaceName = interfaceName,
            addresses = URNETWORK_TUN_ADDRESSES,
            mtu = URNETWORK_MTU,
            controlPlaneEndpoints = controlPlaneEndpoints,
            parentHelperLeaseId = parentHelperLeaseId,
        )

        internal fun controlPlanePinsJson(endpoints: List<UrnetworkControlPlaneEndpoint>): String {
            val grouped = endpoints.groupBy(UrnetworkControlPlaneEndpoint::hostname)
            val allowed = (REQUIRED_CONTROL_PLANE_HOSTS + OPTIONAL_CONTROL_PLANE_HOSTS).distinct()
            require(grouped.keys.all { it in allowed })
            return org.json.JSONObject().apply {
                allowed.forEach { host ->
                    put(host, org.json.JSONArray(grouped[host].orEmpty().map { it.address }))
                }
                // No route is added for the apex. A query for it must fail closed.
                put("ur.network", org.json.JSONArray())
            }.toString()
        }

        private fun resolveControlPlaneEndpoints(ipv6Enabled: Boolean): List<UrnetworkControlPlaneEndpoint> =
            DnsOverHttpsUpstreamResolver(ipv4Only = !ipv6Enabled).use { doh ->
                val resolver = UpstreamBypassResolver(scopedLookup = { host, cancellation ->
                    if (ipv6Enabled) doh.lookup(host, cancellation) else doh.lookupIpv4(host, cancellation)
                })
                resolveControlPlaneEndpoints(ipv6Enabled, resolver)
            }

        internal fun resolveControlPlaneEndpoints(
            ipv6Enabled: Boolean = true,
            resolve: (String) -> List<String>,
        ): List<UrnetworkControlPlaneEndpoint> {
            val resolver = UpstreamBypassResolver(lookup = { host ->
                resolve(host).map { java.net.InetAddress.getByName(RouteInputs.ip(it).literal) }.toTypedArray()
            })
            return resolveControlPlaneEndpoints(ipv6Enabled, resolver)
        }

        private fun resolveControlPlaneEndpoints(
            ipv6Enabled: Boolean,
            resolver: UpstreamBypassResolver,
        ): List<UrnetworkControlPlaneEndpoint> = resolver.resolveHostRoutes(
            REQUIRED_CONTROL_PLANE_HOSTS, OPTIONAL_CONTROL_PLANE_HOSTS, ipv6Enabled,
        ).flatMap { (host, routes) ->
            routes.map { route -> UrnetworkControlPlaneEndpoint(host, route.substringBefore('/')) }
        }

        private fun openPlatformTunnel(): ManagedUrnetworkTunnel {
            val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            return when {
                os.startsWith("linux") -> ManagedUrnetworkTunnel(LinuxTunDevice.open("ozero-urnet"))
                os.startsWith("windows") -> openWindowsTunnel()
                else -> throw UnsupportedOperationException("URnetwork desktop supports Windows and Linux only")
            }
        }

        internal fun openWindowsTunnel(
            copyRuntime: (String, Path) -> Unit = ::copyResource,
            openTunnel: (Path, TunnelOptions) -> PacketTunnelDevice = { path, options ->
                WintunTunnelProvider(path, WindowsUrnetworkInterfaceConfigurator()).open(options)
            },
        ): ManagedUrnetworkTunnel {
            val directory = createPrivateDirectory()
            val wintun = directory.resolve("wintun.dll")
            try {
                copyRuntime("/native/warp/windows-x86_64/wintun.dll", wintun)
                val tunnel = openTunnel(
                    wintun,
                    TunnelOptions(
                        name = WINDOWS_INTERFACE_NAME,
                        mtu = URNETWORK_MTU,
                        addresses = URNETWORK_TUN_ADDRESSES,
                    ),
                )
                return ManagedUrnetworkTunnel(
                    tunnel = tunnel,
                    cleanup = { deleteTree(directory) },
                )
            } catch (failure: WintunStartupCleanupException) {
                throw retryWindowsStartupCleanup(failure, directory)
            } catch (failure: WintunException) {
                runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
                throw if (failure.windowsError == WINDOWS_ACCESS_DENIED) {
                    IOException(
                        "Windows denied access to the URnetwork adapter. " +
                            "The Ozero network service does not yet manage this adapter.",
                        failure,
                    )
                } else {
                    failure
                }
            } catch (failure: Throwable) {
                runCatching { deleteTree(directory) }.onFailure(failure::addSuppressed)
                throw failure
            }
        }

        private const val WINDOWS_ACCESS_DENIED = 5
        private const val WINDOWS_INTERFACE_NAME = "OzeroUrnet"
    }
}

private fun retryWindowsStartupCleanup(failure: WintunStartupCleanupException, directory: Path): Throwable {
    val cleanup = RetryableUrnetworkStartupCleanup(
        listOf(failure.pendingCleanup, AutoCloseable { deleteTree(directory) }),
    )
    return try {
        cleanup.close()
        failure.cause ?: failure
    } catch (cleanupFailure: Throwable) {
        failure.addSuppressed(cleanupFailure)
        UrnetworkStartupCleanupException(failure, cleanup)
    }
}

private fun copyResource(resource: String, destination: Path) {
    val input = UrnetworkDesktopHostAdapter::class.java.getResourceAsStream(resource)
        ?: throw IOException("A required Wintun runtime is missing from the desktop package")
    input.use { Files.copy(it, destination) }
}

private fun createPrivateDirectory(): Path {
    val permissions = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )
    return try {
        Files.createTempDirectory("ozero-urnetwork-tun-", PosixFilePermissions.asFileAttribute(permissions))
    } catch (_: UnsupportedOperationException) {
        Files.createTempDirectory("ozero-urnetwork-tun-")
    }
}

private fun deleteTree(root: Path) {
    if (!Files.exists(root)) return
    Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
}

private class CompositeRouteLease(
    private var routeLease: AutoCloseable?,
    private var tunLease: AutoCloseable?,
) : AutoCloseable {
    @Synchronized
    override fun close() {
        try {
            // Keep the TUN lease until all routes have been removed, including across retries.
            routeLease?.close()
            routeLease = null
            tunLease?.close()
            tunLease = null
        } catch (failure: Throwable) {
            throw IllegalStateException("URnetwork route cleanup failed", failure)
        }
    }
}

internal class WindowsUrnetworkInterfaceConfigurator private constructor(
    private val commandRunner: ((String, Map<String, String>) -> String)?,
    private val systemRoot: String?,
    private val launch: (ProcessBuilder) -> Process,
    private val expectedInterfaceIndex: Int?,
) : WindowsTunnelConfigurator {
    constructor(commandRunner: ((String, Map<String, String>) -> String)? = null) :
        this(commandRunner, System.getenv("SystemRoot"), ProcessBuilder::start, null)

    constructor(expectedInterfaceIndex: Int, commandRunner: ((String, Map<String, String>) -> String)? = null) :
        this(commandRunner, System.getenv("SystemRoot"), ProcessBuilder::start, expectedInterfaceIndex)

    constructor(systemRoot: String?, launch: (ProcessBuilder) -> Process) : this(null, systemRoot, launch, null)

    init {
        require(expectedInterfaceIndex == null || expectedInterfaceIndex > 0) { "Invalid Wintun interface index" }
    }

    private val adapterGuard: String
        get() = if (expectedInterfaceIndex == null) {
            ""
        } else {
            "if ([int]\u0024adapter.ifIndex -ne [int]\u0024env:OZERO_TUN_EXPECTED_INDEX) " +
                "{ throw 'Tunnel adapter identity changed' }; "
        }

    private val ownedAddresses = linkedSetOf<String>()
    private var originalMtu: Map<String, Int> = emptyMap()

    fun requireExpectedWintunAdapter(options: TunnelOptions, expectedDescription: String) {
        val result = runCommand(
            "\u0024adapter=Get-NetAdapter -Name \u0024env:OZERO_TUN_ALIAS -ErrorAction Stop; " +
                adapterGuard +
                "if (\u0024adapter.InterfaceDescription -cne \u0024env:OZERO_TUN_DESCRIPTION) { throw 'Unexpected tunnel adapter identity' }; 'OK'",
            mapOf("OZERO_TUN_ALIAS" to options.name, "OZERO_TUN_DESCRIPTION" to expectedDescription),
        )
        if (result.lineSequence().none { it.trim() == "OK" }) {
            throw IOException("The existing Wintun adapter does not match the Ozero policy interface identity")
        }
    }

    override fun configure(options: TunnelOptions) {
        val commonEnvironment = mapOf("OZERO_TUN_ALIAS" to options.name)
        for (address in options.addresses) {
            val (ip, prefix) = address.split('/', limit = 2)
            val family = if (ip.contains(':')) "IPv6" else "IPv4"
            val env = commonEnvironment + mapOf(
                "OZERO_TUN_ADDRESS" to ip,
                "OZERO_TUN_PREFIX" to prefix,
            )
            val result = runCommand(
                "\u0024ErrorActionPreference='Stop'; " +
                    "\u0024adapter=Get-NetAdapter -Name \u0024env:OZERO_TUN_ALIAS -ErrorAction Stop; " +
                    adapterGuard +
                    "\u0024index=\u0024adapter.ifIndex; " +
                    "\u0024existing=Get-NetIPAddress -InterfaceIndex \u0024index " +
                    "-IPAddress \u0024env:OZERO_TUN_ADDRESS -ErrorAction SilentlyContinue; " +
                    "if (\u0024existing) { 'EXISTING' } else { " +
                    "New-NetIPAddress -InterfaceIndex \u0024index -IPAddress \u0024env:OZERO_TUN_ADDRESS " +
                    "-PrefixLength \u0024env:OZERO_TUN_PREFIX -AddressFamily $family " +
                    "-PolicyStore ActiveStore -ErrorAction Stop | Out-Null; 'ADDED' }",
                env,
            )
            if (result.lineSequence().any { it.trim() == "ADDED" }) ownedAddresses += ip
        }
        originalMtu = listOf("IPv4", "IPv6").associateWith { family ->
            val output = runCommand(
                "\u0024adapter=Get-NetAdapter -Name \u0024env:OZERO_TUN_ALIAS -ErrorAction Stop; " +
                    adapterGuard +
                    "(Get-NetIPInterface -InterfaceIndex \u0024adapter.ifIndex -AddressFamily $family -ErrorAction Stop).NlMtuBytes",
                commonEnvironment,
            )
            output.lineSequence().mapNotNull(String::toIntOrNull).lastOrNull()
                ?: throw IOException("Windows tunnel interface MTU snapshot is invalid")
        }
        listOf("IPv4", "IPv6").forEach { family ->
            runCommand(
                "\u0024adapter=Get-NetAdapter -Name \u0024env:OZERO_TUN_ALIAS -ErrorAction Stop; " +
                    adapterGuard +
                    "Set-NetIPInterface -InterfaceIndex \u0024adapter.ifIndex -AddressFamily $family " +
                    "-NlMtuBytes \u0024env:OZERO_TUN_MTU -ErrorAction Stop | Out-Null",
                commonEnvironment + ("OZERO_TUN_MTU" to options.mtu.toString()),
            )
        }
    }

    override fun cleanup(options: TunnelOptions) {
        val environment = mapOf("OZERO_TUN_ALIAS" to options.name)
        for (ip in ownedAddresses.toList()) {
            runCommand(
                "\u0024ErrorActionPreference='Stop'; " +
                    "\u0024adapter=Get-NetAdapter -Name \u0024env:OZERO_TUN_ALIAS -IncludeHidden " +
                    "-ErrorAction SilentlyContinue; " +
                    "if (\u0024adapter) { " +
                    adapterGuard +
                    "\u0024existing=Get-NetIPAddress -InterfaceIndex \u0024adapter.ifIndex -IPAddress " +
                    "\u0024env:OZERO_TUN_ADDRESS -ErrorAction SilentlyContinue; " +
                    "if (\u0024existing) { " +
                    "Remove-NetIPAddress -InterfaceIndex \u0024adapter.ifIndex -IPAddress " +
                    "\u0024env:OZERO_TUN_ADDRESS " +
                    "-Confirm:\u0024false -ErrorAction Stop | Out-Null; " +
                    "if (Get-NetIPAddress -InterfaceIndex \u0024adapter.ifIndex -IPAddress " +
                    "\u0024env:OZERO_TUN_ADDRESS -ErrorAction SilentlyContinue) { throw 'Owned tunnel address remains configured' } } }; 'OK'",
                environment + ("OZERO_TUN_ADDRESS" to ip),
            )
            ownedAddresses.remove(ip)
        }
        originalMtu.toMap().forEach { (family, mtu) ->
            runCommand(
                "\u0024ErrorActionPreference='Stop'; " +
                    "\u0024adapter=Get-NetAdapter -Name \u0024env:OZERO_TUN_ALIAS -IncludeHidden " +
                    "-ErrorAction SilentlyContinue; " +
                    "if (\u0024adapter) { " +
                    adapterGuard +
                    "Set-NetIPInterface -InterfaceIndex \u0024adapter.ifIndex -AddressFamily $family " +
                    "-NlMtuBytes \u0024env:OZERO_TUN_MTU -ErrorAction Stop | Out-Null; " +
                    "\u0024actual=(Get-NetIPInterface -InterfaceIndex \u0024adapter.ifIndex -AddressFamily $family " +
                    "-ErrorAction Stop).NlMtuBytes; " +
                    "if ([int]\u0024actual -ne [int]\u0024env:OZERO_TUN_MTU) { throw 'Original tunnel MTU was not restored' } }; 'OK'",
                environment + ("OZERO_TUN_MTU" to mtu.toString()),
            )
            originalMtu = originalMtu - family
        }
    }

    private fun runCommand(script: String, environment: Map<String, String>): String {
        val guardedEnvironment = if (expectedInterfaceIndex == null) {
            environment
        } else {
            environment + ("OZERO_TUN_EXPECTED_INDEX" to expectedInterfaceIndex.toString())
        }
        return commandRunner?.invoke(script, guardedEnvironment) ?: runPowerShell(script, guardedEnvironment)
    }

    private fun runPowerShell(script: String, environment: Map<String, String>): String {
        val root = systemRoot ?: throw IOException("Windows system directory is unavailable")
        val executable = Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
        val encoded = java.util.Base64.getEncoder().encodeToString(
            ("\u0024env:PSModulePath = \u0024env:OZERO_TRUSTED_PS_MODULE_PATH\r\n" + script)
                .toByteArray(Charsets.UTF_16LE),
        )
        val builder = ProcessBuilder(
            executable.toString(),
            "-NoLogo",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-EncodedCommand",
            encoded,
        ).redirectErrorStream(true).apply {
            environment().apply {
                clear()
                put("SystemRoot", root)
                put("WINDIR", root)
                put("PSHOME", executable.parent.toString())
                put(
                    "OZERO_TRUSTED_PS_MODULE_PATH",
                    "${Path.of(root, "System32", "WindowsPowerShell", "v1.0", "Modules")};" +
                        Path.of(root, "System32", "WindowsPowerShell", "v1.0", "Modules", "NetTCPIP"),
                )
                putAll(environment)
            }
        }
        var process: Process? = null
        val output = BoundedProcessOutput.run(
            startProcess = { launch(builder).also { process = it } },
            timeoutMillis = 20_000,
            maximumOutputBytes = MAX_COMMAND_OUTPUT_BYTES,
            failOnNonZeroExit = false,
            timeoutMessage = "Windows tunnel interface configuration timed out",
        )
        val completed = checkNotNull(process)
        if (completed.exitValue() != 0) {
            throw IOException(
                "Windows tunnel interface configuration failed" +
                    if (output.isBlank()) "" else ": ${output.trim()}",
            )
        }
        return output
    }

    private companion object {
        const val MAX_COMMAND_OUTPUT_BYTES = 4096
    }
}

internal class UrnetworkTunnelFactory(
    private val opener: () -> ManagedUrnetworkTunnel,
) {
    fun open(): ManagedUrnetworkTunnel = opener()
}

internal class ManagedUrnetworkTunnel(
    private val tunnel: PacketTunnelDevice,
    private val cleanup: () -> Unit = {},
) : PacketTunnelDevice {
    private var tunnelClosed = false
    private var cleanupComplete = false
    override val name: String get() = tunnel.name
    override fun readPacket(): ByteArray? = tunnel.readPacket()
    override fun writePacket(packet: ByteArray) = tunnel.writePacket(packet)

    @Synchronized
    override fun close() {
        try {
            if (!tunnelClosed) {
                tunnel.close()
                tunnelClosed = true
            }
        } finally {
            if (!cleanupComplete) {
                cleanup()
                cleanupComplete = true
            }
        }
    }
}

internal class UrnetworkStartupCleanupException(
    cause: Throwable,
    val pendingCleanup: AutoCloseable,
) : IOException("URnetwork startup failed and cleanup must be retried", cause)

internal class RetryableUrnetworkStartupCleanup(
    resources: List<AutoCloseable>,
) : AutoCloseable {
    private val pending = resources.toMutableList()

    @Synchronized
    override fun close() {
        var failure: Throwable? = null
        val stillPending = mutableListOf<AutoCloseable>()
        pending.forEach { resource ->
            runCatching { resource.close() }
                .onFailure { error ->
                    stillPending += resource
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
        }
        pending.clear()
        pending += stillPending
        failure?.let { throw IOException("URnetwork startup cleanup is still pending", it) }
    }
}
