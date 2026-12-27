package ru.ozero.desktop.vpn.routing

import com.sun.jna.Memory
import java.io.IOException
import java.io.Reader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.DesktopIoExecutors
import ru.ozero.desktop.engines.warp.isScopedWarpTargetAddress
import ru.ozero.desktop.vpn.windows.JnaWindowsLibrary
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.windows.WindowsLibraryCalls
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

internal interface WindowsTransferableEgressGuard : AutoCloseable {
    fun hold()
    fun stage(request: WindowsEgressGuardRequest)
    fun resume(request: WindowsEgressGuardRequest)
}

internal interface WindowsTransferableRouteLease : AutoCloseable {
    fun transferGuard(): WindowsTransferableEgressGuard
}

internal object WindowsBridgeAdapterResolver {
    fun interfaceIndexForEgress(interfaceName: String, output: String): Int {
        if (!interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,10}"))) {
            throw RouteConfigurationException("Invalid Windows bridge egress interface name")
        }
        val records = output.lineSequence().filter { it.startsWith("BRIDGE|") }.toList()
        if (records.size != 1) {
            throw RouteConfigurationException("Windows bridge adapter identity is missing or ambiguous")
        }
        val fields = records.single().split('|')
        if (fields.size != 5 || fields[2] != interfaceName || !fields[3].equals("Up", ignoreCase = true)) {
            throw RouteConfigurationException("Windows bridge adapter is not the expected active interface")
        }
        val interfaceIndex = fields[1].toIntOrNull()
            ?: throw RouteConfigurationException("Windows bridge adapter index is invalid")
        if (interfaceIndex <= 0) {
            throw RouteConfigurationException("Windows bridge adapter index is invalid")
        }
        if (!fields[4].equals("False", ignoreCase = true)) {
            throw RouteConfigurationException("Windows bridge egress must use a non-hardware tunnel adapter")
        }
        return interfaceIndex
    }
}

internal data class UpstreamRoute(
    val tunnelIfIndex: Int,
    val interfaceIndex: Int,
    val nextHop: String,
    val selectedPrefix: String,
    val hardwareInterface: Boolean,
)

internal data class RouteEntry(
    val destinationPrefix: String,
    val interfaceIndex: Int,
    val nextHop: String,
    val routeMetric: Int,
)

internal data class WarpRouteTarget(
    val destinationPrefix: String,
    val interfaceIndex: Int,
)

internal data class WindowsEgressGuardRequest(
    val tunnelInterfaceIndex: Int,
    val bypassEndpoints: List<WindowsEgressGuard.BypassEndpoint>,
    val ownedRoutes: List<WindowsEgressGuard.OwnedRoute>,
    val protectedNetworks: List<String>,
    val permittedEgressInterfaceIndices: List<Int>,
    val warpTelegramEndpoints: List<WindowsEgressGuard.WarpTelegramEndpoint>,
    val recoverRoute: (WindowsEgressGuard.OwnedRoute) -> Unit,
)

internal interface WindowsRouteBackend : WindowsDnsBackend {
    fun findRoute(interfaceName: String, address: String): UpstreamRoute
    fun findBridgeAdapter(interfaceName: String): String
    fun existingRoutes(prefix: String): List<RouteEntry>
    fun addRoute(entry: RouteEntry)
    fun removeRoute(entry: RouteEntry)
}

class WindowsRouteConfigurator internal constructor(
    private val isWindows: () -> Boolean,
    private val backendFactory: () -> WindowsRouteBackend,
    private val recoverOrphanedGuard: (WindowsRouteBackend) -> Unit,
    private val dnsRecoveryJournal: WindowsDnsRecoveryJournal? = null,
    private val routeDelegate: RouteConfigurator? = null,
    private val acquireEgressGuard: (WindowsEgressGuardRequest) -> AutoCloseable = { request ->
        WindowsEgressGuard.acquire(
            tunnelInterfaceIndex = request.tunnelInterfaceIndex,
            bypassEndpoints = request.bypassEndpoints,
            ownedRoutes = request.ownedRoutes,
            protectedNetworks = request.protectedNetworks,
            permittedEgressInterfaceIndices = request.permittedEgressInterfaceIndices,
            warpTelegramEndpoints = request.warpTelegramEndpoints,
            recoverRoute = request.recoverRoute,
        )
    },
) : RouteConfigurator {
    constructor() : this(
        isWindows = { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) },
        backendFactory = { PowerShellRunner() },
        recoverOrphanedGuard = { runner ->
            WindowsEgressGuard.recoverOrphanedLease { route ->
                runner.removeRoute(
                    RouteEntry(route.destinationPrefix, route.interfaceIndex, route.nextHop, route.routeMetric),
                )
            }
        },
        routeDelegate = ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.shared,
    )

    internal constructor(dnsRecoveryJournal: WindowsDnsRecoveryJournal) : this(
        isWindows = { System.getProperty("os.name").startsWith("Windows", ignoreCase = true) },
        backendFactory = { PowerShellRunner() },
        recoverOrphanedGuard = { runner ->
            WindowsEgressGuard.recoverOrphanedLease { route ->
                runner.removeRoute(
                    RouteEntry(route.destinationPrefix, route.interfaceIndex, route.nextHop, route.routeMetric),
                )
            }
        },
        dnsRecoveryJournal = dnsRecoveryJournal,
        routeDelegate = null,
    )

    internal fun verifyWarpTelegramRoute(interfaceName: String, endpointAddress: String): UpstreamRoute {
        val endpoint = RouteInputs.ip(endpointAddress)
        require(
            endpoint.family == 4 &&
                isScopedWarpTargetAddress(endpoint.literal, 443)
        ) { "WARP scoped route verification requires an allowlisted IPv4 endpoint" }
        return backendFactory().findRoute(interfaceName, endpoint.literal).also { selected ->
            ru.ozero.desktop.vpn.windows.requireWindowsWarpTelegramRouteSelection(
                interfaceName,
                endpoint.literal,
                selected,
            )
        }
    }

    /** Service startup calls this before accepting clients; an error keeps the broker unavailable. */
    internal fun recoverServiceNetworkState() {
        require(isWindows()) { "Windows network recovery can only run on Windows" }
        val runner = backendFactory()
        recoverOrphanedGuard(runner)
        dnsRecoveryJournal?.recover(runner)
    }

    fun verifyEgressTarget(plan: RoutePlan) {
        require(plan.egressOnly) { "WARP egress validation requires an egress-only route plan" }
        val endpoint = RouteInputs.network(plan.bypassRoutes.first()).address.literal
        val upstream = backendFactory().findRoute(plan.interfaceName, endpoint)
        require(
            upstream.tunnelIfIndex > 0 &&
                upstream.tunnelIfIndex != upstream.interfaceIndex &&
                upstream.hardwareInterface,
        ) { "WARP egress interface or physical peer route is not ready" }
    }

    override fun activate(plan: RoutePlan): AutoCloseable = activateInternal(plan, null)

    internal fun activateUnderGuard(plan: RoutePlan, guard: WindowsTransferableEgressGuard): AutoCloseable =
        activateInternal(plan, guard)

    private fun activateInternal(plan: RoutePlan, heldGuard: WindowsTransferableEgressGuard?): AutoCloseable {
        require(isWindows()) {
            "Windows route configurator can only run on Windows"
        }
        require(plan.fwmark == null) {
            "Windows route plans must not specify a Linux fwmark"
        }
        require(plan.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "Invalid Windows Wintun interface alias"
        }
        routeDelegate?.let {
            require(heldGuard == null) { "A delegated route cannot consume a service-owned guard" }
            return it.activate(plan)
        }

        val tunnelRoutes = plan.tunnelRoutes.map(RouteInputs::network)
        val bypassRoutes = plan.bypassRoutes.map(RouteInputs::network)
        require(bypassRoutes.isNotEmpty()) { "Windows routes require an upstream endpoint" }
        plan.addresses.forEach(RouteInputs::addressPrefix)
        require(
            bypassRoutes.all {
                it.prefix.substringAfterLast('/').toInt() == it.address.prefixBits
            }
        ) {
            "Windows bypass routes must be numeric endpoint host routes (/32 or /128)"
        }

        val fullTunnel = WindowsRouteSafety.isFullTunnel(plan)
        val needsEgressGuard = fullTunnel || plan.bypassLan
        require(heldGuard == null || needsEgressGuard) { "A held guard requires protected routes" }
        require(plan.warpTelegramRoutes.isEmpty() || needsEgressGuard) {
            "WARP scoped routes require the protected full-tunnel route lease"
        }
        require(plan.dnsServers.isEmpty() || fullTunnel || plan.bypassLan) {
            "Windows tunnel DNS requires a full-tunnel egress guard"
        }

        val runner = backendFactory()
        if (!needsEgressGuard) recoverOrphanedGuard(runner)
        val permittedEgressInterfaceIndices = plan.permittedEgressInterfaces.map { name ->
            WindowsBridgeAdapterResolver.interfaceIndexForEgress(name, runner.findBridgeAdapter(name))
        }.distinct()
        require(permittedEgressInterfaceIndices.size == plan.permittedEgressInterfaces.size) {
            "Bridge egress interface identities must be unique"
        }
        val warpTelegramRoutes = plan.warpTelegramRoutes.map { route ->
            val network = RouteInputs.network(route.destinationPrefix)
            val interfaceIndex = try {
                WindowsBridgeAdapterResolver.interfaceIndexForEgress(
                    route.interfaceName,
                    runner.findBridgeAdapter(route.interfaceName),
                )
            } catch (failure: RouteConfigurationException) {
                throw RouteConfigurationException(
                    "The selected WARP scoped route interface is unavailable or untrusted",
                    failure,
                )
            }
            WarpRouteTarget(network.prefix, interfaceIndex)
        }
        return RouteActivation(
            plan, heldGuard, runner, tunnelRoutes, bypassRoutes, fullTunnel, needsEgressGuard,
            permittedEgressInterfaceIndices, warpTelegramRoutes, dnsRecoveryJournal, acquireEgressGuard,
            ::WindowsRouteLease,
        ).activate()
    }

    private class WindowsRouteLease(
        entries: List<RouteEntry>,
        private val runner: WindowsRouteBackend,
        private val egressGuard: AutoCloseable?,
        private val dnsLease: AutoCloseable?,
    ) : WindowsTransferableRouteLease {
        private val remainingEntries = entries.toMutableList()
        private var dnsClosed = dnsLease == null
        private var egressGuardClosed = egressGuard == null
        private var closed = false
        private var transferred = false
        private var held = false

        @Synchronized
        override fun transferGuard(): WindowsTransferableEgressGuard {
            check(!closed || transferred) { "Windows route lease is closed" }
            val guard = egressGuard as? WindowsTransferableEgressGuard
                ?: throw IllegalStateException("Windows route lease has no transferable guard")
            if (transferred) return guard
            if (!held) {
                guard.hold()
                held = true
            }
            removeRoutesAndDns()
            transferred = true
            closed = true
            return guard
        }

        @Synchronized
        override fun close() {
            if (closed) return
            removeRoutesAndDns()
            if (!egressGuardClosed) {
                egressGuard?.close()
                egressGuardClosed = true
            }
            closed = true
        }

        private fun removeRoutesAndDns() {
            val failures = mutableListOf<Throwable>()
            remainingEntries.asReversed().toList().forEach { entry ->
                try {
                    runner.removeRoute(entry)
                    remainingEntries.remove(entry)
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
            if (failures.isNotEmpty()) {
                val error = RouteConfigurationException(
                    "Failed to remove all routes owned by this Windows lease; WFP guard remains installed",
                    failures.first(),
                )
                failures.drop(1).forEach(error::addSuppressed)
                throw error
            }
            if (!dnsClosed) {
                dnsLease?.close()
                dnsClosed = true
            }
        }
    }

    internal class PowerShellRunner internal constructor(
        systemDirectoryOverride: Path? = null,
        private val processLauncher: (ProcessBuilder) -> Process = { it.start() },
    ) : WindowsRouteBackend {
        private val systemDirectory = systemDirectoryOverride ?: resolveSystemDirectory {
            JnaWindowsLibrary(WindowsSystemLibraries.kernel32)
        }
        private val windowsRoot = systemDirectory.parent
            ?: throw RouteConfigurationException("Windows system directory has no parent")
        private val powershellHome = systemDirectory.resolve("WindowsPowerShell").resolve("v1.0")
        private val trustedModulePath = powershellHome.resolve("Modules")
        private val executable = powershellHome.resolve("powershell.exe")

        init {
            if (!Files.isRegularFile(executable) || !Files.isDirectory(trustedModulePath)) {
                throw RouteConfigurationException("Windows PowerShell or its trusted modules were not found")
            }
        }

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute {
            val output = run(
                FIND_ROUTE,
                mapOf("TUNNEL_ALIAS" to interfaceName, "REMOTE_IP" to address),
                timeout = ROUTE_LOOKUP_TIMEOUT,
            )
            val fields = output.lineSequence().firstOrNull { it.startsWith("ROUTE|") }
                ?.split('|')
                ?: throw RouteConfigurationException("PowerShell did not return an upstream route snapshot")
            if (fields.size != 7) {
                throw RouteConfigurationException("Windows route snapshot had an invalid shape")
            }
            val tunnelIfIndex = fields[1].toIntOrNull()
                ?: throw RouteConfigurationException("Invalid tunnel interface index")
            val interfaceIndex = fields[2].toIntOrNull()
                ?: throw RouteConfigurationException("Invalid upstream interface index")
            val nextHop = runCatching { RouteInputs.ip(fields[3]) }.getOrElse {
                throw RouteConfigurationException("Upstream route returned a non-numeric next hop", it)
            }.literal
            val selected = runCatching { RouteInputs.network(fields[4]) }.getOrElse {
                throw RouteConfigurationException("Upstream route returned a non-numeric prefix", it)
            }
            val metric = fields[5].toIntOrNull()
                ?: throw RouteConfigurationException("Invalid upstream route metric")
            val hardwareInterface = fields[6].equals("True", ignoreCase = true)
            if (!fields[6].equals("True", ignoreCase = true) && !fields[6].equals("False", ignoreCase = true)) {
                throw RouteConfigurationException("Invalid physical interface flag in route snapshot")
            }
            val addressFamily = RouteInputs.ip(address).family
            if (tunnelIfIndex <= 0 || interfaceIndex <= 0 || metric < 0) {
                throw RouteConfigurationException("Invalid values in upstream route snapshot")
            }
            if (addressFamily != selected.address.family || addressFamily != RouteInputs.ip(nextHop).family) {
                throw RouteConfigurationException("Upstream route snapshot has a mismatched IP family")
            }
            return UpstreamRoute(tunnelIfIndex, interfaceIndex, nextHop, selected.prefix, hardwareInterface)
        }

        override fun findBridgeAdapter(interfaceName: String): String = run(
            BRIDGE_ADAPTER,
            mapOf("BRIDGE_INTERFACE" to interfaceName),
        )

        override fun existingRoutes(prefix: String): List<RouteEntry> {
            val output = run(EXISTING_ROUTES, mapOf("DESTINATION_PREFIX" to prefix))
            val routes = output.lineSequence().mapNotNull { parseExistingRoute(it, prefix) }.toList()
            val hasNone = output.lineSequence().any { it.trim() == "NONE" }
            if (routes.isEmpty() && !hasNone) {
                throw RouteConfigurationException("Windows route snapshot was missing")
            }
            if (routes.isNotEmpty() && hasNone) {
                throw RouteConfigurationException("Windows route snapshot was ambiguous")
            }
            return routes
        }

        private fun parseExistingRoute(line: String, prefix: String): RouteEntry? {
            val fields = line.split('|')
            if (fields[0] != "ROUTE") return null
            if (fields.size != 4) throw RouteConfigurationException("Invalid route snapshot shape")
            val interfaceIndex = parseRouteNumber(fields[1], "Invalid interface index in route snapshot")
            val nextHop = runCatching { RouteInputs.ip(fields[2]).literal }.getOrElse {
                throw RouteConfigurationException("Existing route returned a non-numeric next hop")
            }
            val metric = parseRouteNumber(fields[3], "Invalid metric in route snapshot")
            if (interfaceIndex <= 0 || metric < 0) {
                throw RouteConfigurationException("Invalid values in existing route snapshot")
            }
            return RouteEntry(prefix, interfaceIndex, nextHop, metric)
        }

        private fun parseRouteNumber(value: String, message: String): Int =
            value.toIntOrNull() ?: throw RouteConfigurationException(message)

        override fun addRoute(entry: RouteEntry) {
            validateRoute(entry)
            run(
                ADD_ROUTE,
                mapOf(
                    "DESTINATION_PREFIX" to entry.destinationPrefix,
                    "INTERFACE_INDEX" to entry.interfaceIndex.toString(),
                    "NEXT_HOP" to entry.nextHop,
                    "ROUTE_METRIC" to entry.routeMetric.toString(),
                ),
                requireOutput = false,
            )
        }

        override fun removeRoute(entry: RouteEntry) {
            validateRoute(entry)
            run(
                REMOVE_ROUTE,
                mapOf(
                    "DESTINATION_PREFIX" to entry.destinationPrefix,
                    "INTERFACE_INDEX" to entry.interfaceIndex.toString(),
                    "NEXT_HOP" to entry.nextHop,
                    "ROUTE_METRIC" to entry.routeMetric.toString(),
                ),
                requireOutput = false,
            )
        }

        private fun validateRoute(entry: RouteEntry) {
            val network = RouteInputs.network(entry.destinationPrefix)
            require(entry.interfaceIndex > 0 && entry.routeMetric >= 0) { "Invalid Windows route identity" }
            require(RouteInputs.ip(entry.nextHop).family == network.address.family) { "Route next-hop family mismatch" }
        }

        override fun owner(interfaceIndex: Int, expectedName: String): WindowsDnsOwner {
            require(interfaceIndex > 0 && expectedName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")))
            val output = run(
                GET_DNS_OWNER,
                mapOf("INTERFACE_INDEX" to interfaceIndex.toString(), "TUNNEL_ALIAS" to expectedName),
            )
            val guid = runCatching { java.util.UUID.fromString(output.trim()).toString() }.getOrElse {
                throw RouteConfigurationException("Invalid Windows tunnel adapter GUID", it)
            }
            return WindowsDnsOwner(interfaceIndex, guid, expectedName)
        }

        override fun isGone(owner: WindowsDnsOwner): Boolean {
            require(owner.guid == java.util.UUID.fromString(owner.guid).toString())
            val output = run(DNS_OWNER_EXISTS, mapOf("TUNNEL_GUID" to owner.guid)).trim()
            return when (output) {
                "PRESENT" -> false
                "ABSENT" -> true
                else -> throw RouteConfigurationException("Invalid Windows adapter presence result")
            }
        }

        override fun apply(record: WindowsDnsRecord) = changeOwnedDns(record, false)

        override fun restore(record: WindowsDnsRecord) = changeOwnedDns(record, true)

        private fun changeOwnedDns(record: WindowsDnsRecord, restoring: Boolean) {
            val owner = record.owner
            require(owner.guid == java.util.UUID.fromString(owner.guid).toString())
            require(owner.name.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")) && owner.index > 0)
            record.previous.validate()
            record.desired.validate()
            check(record.previousModeKnown) { "Old DNS journal does not establish the previous assignment mode" }
            fun addresses(snapshot: WindowsDnsSnapshot): String =
                (snapshot.configuredV4 + snapshot.configuredV6).joinToString(",") { RouteInputs.ip(it).literal }
            run(
                CHANGE_OWNED_DNS,
                mapOf(
                    "INTERFACE_INDEX" to owner.index.toString(),
                    "TUNNEL_ALIAS" to owner.name,
                    "TUNNEL_GUID" to owner.guid,
                    "DNS_PREVIOUS" to addresses(record.previous),
                    "DNS_DESIRED" to addresses(record.desired),
                    "DNS_RESTORE" to restoring.toString(),
                ),
                requireOutput = false,
            )
        }

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot {
            require(interfaceIndex > 0) { "Windows tunnel interface index must be positive" }
            val output = run(GET_DNS, mapOf("INTERFACE_INDEX" to interfaceIndex.toString()))
            val records = output.lineSequence().mapNotNull { line ->
                val fields = line.split('|', limit = 4)
                if (fields.size == 4 && fields[0] == "DNS") fields[1] to (fields[2] to fields[3]) else null
            }.toList()
            if (records.size != 2 || records.map { it.first }.toSet() != setOf("IPv4", "IPv6")) {
                throw RouteConfigurationException("Windows DNS snapshot had an invalid shape")
            }
            val recordsByFamily = records.toMap()
            fun parse(family: String): List<String> {
                val (mode, value) = recordsByFamily.getValue(family)
                if (mode != "AUTO" && (mode != "STATIC" || value.isEmpty())) {
                    throw RouteConfigurationException("Windows DNS assignment mode was invalid")
                }
                if (value.isEmpty()) return emptyList()
                val expectedFamily = if (family == "IPv4") 4 else 6
                return value.split(',').map { address ->
                    val parsed = runCatching { RouteInputs.ip(address) }.getOrElse {
                        throw RouteConfigurationException("Windows DNS snapshot contained an invalid address", it)
                    }
                    if (parsed.family != expectedFamily) {
                        throw RouteConfigurationException("Windows DNS snapshot contained a mismatched address family")
                    }
                    parsed.literal
                }
            }
            return WindowsDnsSnapshot(
                parse("IPv4"), parse("IPv6"),
                recordsByFamily.getValue("IPv4").first == "AUTO", recordsByFamily.getValue("IPv6").first == "AUTO",
            )
        }

        internal fun run(
            script: String,
            environment: Map<String, String>,
            timeout: Duration = COMMAND_TIMEOUT,
            requireOutput: Boolean = true,
        ): String {
            val hardenedScript = "\u0024ProgressPreference = 'SilentlyContinue'\r\n" +
                "\u0024env:PSModulePath = \u0024env:OZERO_TRUSTED_PS_MODULE_PATH\r\n" + script
            val encoded = Base64.getEncoder().encodeToString(hardenedScript.toByteArray(StandardCharsets.UTF_16LE))
            val builder = ProcessBuilder(
                executable.toString(),
                "-NoLogo",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-EncodedCommand",
                encoded,
            ).redirectErrorStream(true)
            builder.environment().apply {
                clear()
                put("SystemRoot", windowsRoot.toString())
                put("WINDIR", windowsRoot.toString())
                put("PSHOME", powershellHome.toString())
                put("PATH", systemDirectory.toString())
                put("PSModulePath", trustedModulePath.toString())
                put("OZERO_TRUSTED_PS_MODULE_PATH", trustedModulePath.toString())
            }
            environment.forEach { (name, value) -> builder.environment()["OZERO_" + name] = value }
            val process = try {
                processLauncher(builder)
            } catch (failure: IOException) {
                throw RouteConfigurationException("Could not start Windows PowerShell", failure)
            }
            val outputFuture = CompletableFuture.supplyAsync({
                process.inputStream.reader(StandardCharsets.UTF_8).use(::readBoundedOutput)
            }, DesktopIoExecutors.processOutput)
            WindowsPowerShellProcess.awaitCompletion(process, timeout.seconds, TimeUnit.SECONDS) {
                outputFuture.cancel(true)
            }

            val status = process.exitValue()
            if (status != 0) {
                throw RouteConfigurationException("Windows route command failed with status $status")
            }
            return readCommandOutput(outputFuture, requireOutput)
        }

        private fun readCommandOutput(outputFuture: CompletableFuture<String>, requireOutput: Boolean): String =
            runCatching { outputFuture.get(2, TimeUnit.SECONDS).trim() }.getOrElse { failure ->
                if (failure !is Exception) throw failure
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                // A successful change must remain owned even if its informational output cannot be read.
                val message = if (failure is InterruptedException) {
                    "Windows route output read was interrupted"
                } else {
                    "Could not read Windows route command output"
                }
                if (requireOutput) throw RouteConfigurationException(message)
                ""
            }

        private fun readBoundedOutput(reader: Reader): String {
            val retained = StringBuilder()
            val buffer = CharArray(1024)
            var truncated = false
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                val remaining = MAX_OUTPUT_CHARS - retained.length
                if (count > remaining) truncated = true
                if (remaining > 0) retained.append(buffer, 0, minOf(count, remaining))
            }
            if (truncated) throw IOException("Windows route output exceeded the limit")
            return retained.toString()
        }

        companion object {
            internal fun resolveSystemDirectory(load: () -> WindowsLibraryCalls): Path {
                val kernel32 = try {
                    load()
                } catch (failure: Throwable) {
                    throw RouteConfigurationException(
                        "Cannot load kernel32 to resolve Windows system directory",
                        failure,
                    )
                }
                try {
                    return readSystemDirectory(kernel32)
                } catch (failure: RouteConfigurationException) {
                    throw failure
                } catch (failure: Throwable) {
                    throw RouteConfigurationException("Cannot resolve Windows system directory", failure)
                }
            }

            private fun readSystemDirectory(kernel32: WindowsLibraryCalls): Path {
                val bufferSize = SYSTEM_DIRECTORY_BUFFER_CHARS
                return Memory(bufferSize.toLong() * 2L).use { buffer ->
                    buffer.clear()
                    val length = kernel32.int("GetSystemDirectoryW", buffer, bufferSize)
                    if (length <= 0 || length >= bufferSize) {
                        throw RouteConfigurationException("GetSystemDirectoryW did not return a valid system directory")
                    }
                    val directory = Path.of(buffer.getWideString(0L))
                    if (!directory.isAbsolute || !Files.isDirectory(directory)) {
                        throw RouteConfigurationException("GetSystemDirectoryW returned an invalid system directory")
                    }
                    directory
                }
            }

            private const val MAX_OUTPUT_CHARS = 4096
            private const val SYSTEM_DIRECTORY_BUFFER_CHARS = 32_768
            private val COMMAND_TIMEOUT = Duration.ofSeconds(12)
            private val ROUTE_LOOKUP_TIMEOUT = Duration.ofSeconds(30)

            private val FIND_ROUTE = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__adapter = Get-NetAdapter -Name __OZERO_DOLLAR__env:OZERO_TUNNEL_ALIAS -ErrorAction Stop | Select-Object -First 1
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__adapter) { throw 'Tunnel adapter not found' }
                if (__OZERO_DOLLAR__adapter.Status -ne 'Up') { throw 'Tunnel adapter is not up' }
                __OZERO_DOLLAR__found = Find-NetRoute -RemoteIPAddress __OZERO_DOLLAR__env:OZERO_REMOTE_IP -ErrorAction Stop
                __OZERO_DOLLAR__route = __OZERO_DOLLAR__found.NetRoute | Select-Object -First 1
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__route) {
                    __OZERO_DOLLAR__route = __OZERO_DOLLAR__found | Where-Object {
                        __OZERO_DOLLAR___.PSObject.Properties['DestinationPrefix'] -and __OZERO_DOLLAR___.PSObject.Properties['NextHop'] -and __OZERO_DOLLAR___.PSObject.Properties['RouteMetric']
                    } | Select-Object -First 1
                }
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__route) { throw 'No upstream route found for endpoint' }
                __OZERO_DOLLAR__upstreamAdapter = Get-NetAdapter -InterfaceIndex __OZERO_DOLLAR__route.InterfaceIndex -ErrorAction Stop | Select-Object -First 1
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__upstreamAdapter) { throw 'Upstream interface not found' }
                Write-Output ('ROUTE|{0}|{1}|{2}|{3}|{4}|{5}' -f __OZERO_DOLLAR__adapter.ifIndex, __OZERO_DOLLAR__route.InterfaceIndex, __OZERO_DOLLAR__route.NextHop, __OZERO_DOLLAR__route.DestinationPrefix, __OZERO_DOLLAR__route.RouteMetric, [bool]__OZERO_DOLLAR__upstreamAdapter.HardwareInterface)
                """,
            )

            private val BRIDGE_ADAPTER = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__adapters = @(Get-NetAdapter -Name __OZERO_DOLLAR__env:OZERO_BRIDGE_INTERFACE -ErrorAction Stop)
                if (__OZERO_DOLLAR__adapters.Count -ne 1) { throw 'Bridge adapter identity is ambiguous' }
                __OZERO_DOLLAR__adapter = __OZERO_DOLLAR__adapters[0]
                if (__OZERO_DOLLAR__adapter.Name -cne __OZERO_DOLLAR__env:OZERO_BRIDGE_INTERFACE) { throw 'Bridge adapter name changed' }
                __OZERO_DOLLAR__hardware = __OZERO_DOLLAR__adapter.PSObject.Properties['HardwareInterface']
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__hardware -or __OZERO_DOLLAR__hardware.Value -isnot [bool]) { throw 'Bridge adapter hardware identity is unavailable' }
                Write-Output ('BRIDGE|{0}|{1}|{2}|{3}' -f [int]__OZERO_DOLLAR__adapter.ifIndex, __OZERO_DOLLAR__adapter.Name, [string]__OZERO_DOLLAR__adapter.Status, [bool]__OZERO_DOLLAR__adapter.HardwareInterface)
                """,
            )

            private val EXISTING_ROUTES = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__routes = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop | Where-Object {
                    __OZERO_DOLLAR___.DestinationPrefix -eq __OZERO_DOLLAR__env:OZERO_DESTINATION_PREFIX
                })
                if (__OZERO_DOLLAR__routes.Count -eq 0) { Write-Output 'NONE' }
                foreach (__OZERO_DOLLAR__route in __OZERO_DOLLAR__routes) {
                    Write-Output ('ROUTE|{0}|{1}|{2}' -f __OZERO_DOLLAR__route.InterfaceIndex, __OZERO_DOLLAR__route.NextHop, __OZERO_DOLLAR__route.RouteMetric)
                }
                """,
            )

            private val ADD_ROUTE = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__null = New-NetRoute -DestinationPrefix __OZERO_DOLLAR__env:OZERO_DESTINATION_PREFIX -InterfaceIndex ([int]__OZERO_DOLLAR__env:OZERO_INTERFACE_INDEX) -NextHop __OZERO_DOLLAR__env:OZERO_NEXT_HOP -RouteMetric ([int]__OZERO_DOLLAR__env:OZERO_ROUTE_METRIC) -PolicyStore ActiveStore -ErrorAction Stop
                Write-Output 'ADDED'
                """,
            )

            private val REMOVE_ROUTE = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__matches = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop | Where-Object {
                    __OZERO_DOLLAR___.DestinationPrefix -eq __OZERO_DOLLAR__env:OZERO_DESTINATION_PREFIX -and
                    __OZERO_DOLLAR___.InterfaceIndex -eq [int]__OZERO_DOLLAR__env:OZERO_INTERFACE_INDEX -and
                    __OZERO_DOLLAR___.NextHop -eq __OZERO_DOLLAR__env:OZERO_NEXT_HOP -and
                    __OZERO_DOLLAR___.RouteMetric -eq [int]__OZERO_DOLLAR__env:OZERO_ROUTE_METRIC
                })
                if (__OZERO_DOLLAR__matches.Count -gt 1) { throw 'Owned route identity is ambiguous' }
                if (__OZERO_DOLLAR__matches.Count -eq 1) {
                    Remove-NetRoute -InputObject __OZERO_DOLLAR__matches[0] -Confirm:__OZERO_DOLLAR__false -ErrorAction Stop
                }
                Write-Output 'REMOVED'
                """,
            )

            private val DNS_OWNER_EXISTS = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__matches = @(Get-NetAdapter -IncludeHidden | Where-Object {
                    ([guid]__OZERO_DOLLAR___.InterfaceGuid).ToString() -eq __OZERO_DOLLAR__env:OZERO_TUNNEL_GUID
                })
                if (__OZERO_DOLLAR__matches.Count -eq 0) { Write-Output 'ABSENT' } else { Write-Output 'PRESENT' }
                """,
            )

            private val GET_DNS_OWNER = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__adapter = @(Get-NetAdapter -IncludeHidden | Where-Object { __OZERO_DOLLAR___.ifIndex -eq [int]__OZERO_DOLLAR__env:OZERO_INTERFACE_INDEX })
                if (__OZERO_DOLLAR__adapter.Count -ne 1 -or
                    __OZERO_DOLLAR__adapter[0].HardwareInterface -isnot [bool] -or
                    __OZERO_DOLLAR__adapter[0].HardwareInterface -ne __OZERO_DOLLAR__false -or
                    __OZERO_DOLLAR__adapter[0].Name -ne __OZERO_DOLLAR__env:OZERO_TUNNEL_ALIAS) {
                    throw 'Tunnel adapter identity mismatch'
                }
                Write-Output (([guid]__OZERO_DOLLAR__adapter[0].InterfaceGuid).ToString())
                """,
            )

            private val READ_DNS_FAMILY = """
                function Get-OzeroDnsFamily(__OZERO_DOLLAR__adapter, __OZERO_DOLLAR__index, __OZERO_DOLLAR__family) {
                    __OZERO_DOLLAR__service = if (__OZERO_DOLLAR__family -eq 'IPv4') { 'Tcpip' } else { 'Tcpip6' }
                    __OZERO_DOLLAR__guid = ([guid]__OZERO_DOLLAR__adapter.InterfaceGuid).ToString('B')
                    __OZERO_DOLLAR__path = "HKLM:\SYSTEM\CurrentControlSet\Services\__OZERO_DOLLAR__service\Parameters\Interfaces\__OZERO_DOLLAR__guid"
                    try {
                        __OZERO_DOLLAR__raw = (Get-ItemProperty -LiteralPath __OZERO_DOLLAR__path -ErrorAction Stop).NameServer
                    } catch [System.Management.Automation.ItemNotFoundException] {
                        __OZERO_DOLLAR__raw = __OZERO_DOLLAR__null
                    }
                    if (__OZERO_DOLLAR__null -ne __OZERO_DOLLAR__raw -and __OZERO_DOLLAR__raw -isnot [string]) { throw 'Unrecognized tunnel DNS source' }
                    __OZERO_DOLLAR__configured = @([string]__OZERO_DOLLAR__raw -split '[,;\s]+' | Where-Object { __OZERO_DOLLAR___ } |
                        ForEach-Object { ([System.Net.IPAddress]::Parse(__OZERO_DOLLAR___)).ToString() })
                    __OZERO_DOLLAR__row = @(Get-DnsClientServerAddress -InterfaceIndex __OZERO_DOLLAR__index -AddressFamily __OZERO_DOLLAR__family -ErrorAction Stop)
                    if (__OZERO_DOLLAR__row.Count -ne 1) { throw 'Tunnel DNS interface family was not unique' }
                    __OZERO_DOLLAR__effective = @(__OZERO_DOLLAR__row[0].ServerAddresses | Where-Object { __OZERO_DOLLAR___ } |
                        ForEach-Object { ([System.Net.IPAddress]::Parse(__OZERO_DOLLAR___)).ToString() })
                    if (__OZERO_DOLLAR__configured.Count -gt 0 -and (__OZERO_DOLLAR__configured -join ',') -ne (__OZERO_DOLLAR__effective -join ',')) {
                        throw 'Tunnel DNS source does not match effective configuration'
                    }
                    [pscustomobject]@{ Row = __OZERO_DOLLAR__row[0]; Configured = __OZERO_DOLLAR__configured; Effective = __OZERO_DOLLAR__effective }
                }
            """.trimIndent()

            private val CHANGE_OWNED_DNS = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__index = [int]__OZERO_DOLLAR__env:OZERO_INTERFACE_INDEX
                __OZERO_DOLLAR__adapter = @(Get-NetAdapter -IncludeHidden | Where-Object { __OZERO_DOLLAR___.ifIndex -eq __OZERO_DOLLAR__index })
                if (__OZERO_DOLLAR__adapter.Count -ne 1 -or
                    __OZERO_DOLLAR__adapter[0].HardwareInterface -isnot [bool] -or
                    __OZERO_DOLLAR__adapter[0].HardwareInterface -ne __OZERO_DOLLAR__false -or
                    __OZERO_DOLLAR__adapter[0].Name -ne __OZERO_DOLLAR__env:OZERO_TUNNEL_ALIAS -or
                    ([guid]__OZERO_DOLLAR__adapter[0].InterfaceGuid).ToString() -ne __OZERO_DOLLAR__env:OZERO_TUNNEL_GUID) {
                    throw 'Tunnel adapter identity changed'
                }
                __OZERO_DOLLAR__previous = @(([string]__OZERO_DOLLAR__env:OZERO_DNS_PREVIOUS).Split(',') |
                    Where-Object { __OZERO_DOLLAR___ } |
                    ForEach-Object { ([System.Net.IPAddress]::Parse(__OZERO_DOLLAR___)).ToString() })
                __OZERO_DOLLAR__desired = @(([string]__OZERO_DOLLAR__env:OZERO_DNS_DESIRED).Split(',') |
                    Where-Object { __OZERO_DOLLAR___ } |
                    ForEach-Object { ([System.Net.IPAddress]::Parse(__OZERO_DOLLAR___)).ToString() })
                $READ_DNS_FAMILY
                __OZERO_DOLLAR__restore = __OZERO_DOLLAR__env:OZERO_DNS_RESTORE -eq 'true'
                __OZERO_DOLLAR__pending = @()
                foreach (__OZERO_DOLLAR__family in @('IPv4', 'IPv6')) {
                    __OZERO_DOLLAR__ipv6 = __OZERO_DOLLAR__family -eq 'IPv6'
                    __OZERO_DOLLAR__filter = { (__OZERO_DOLLAR___ -like '*:*') -eq __OZERO_DOLLAR__ipv6 }
                    __OZERO_DOLLAR__observed = Get-OzeroDnsFamily __OZERO_DOLLAR__adapter[0] __OZERO_DOLLAR__index __OZERO_DOLLAR__family
                    __OZERO_DOLLAR__actual = __OZERO_DOLLAR__observed.Configured -join ','
                    __OZERO_DOLLAR__before = @(__OZERO_DOLLAR__previous | Where-Object __OZERO_DOLLAR__filter)
                    __OZERO_DOLLAR__after = @(__OZERO_DOLLAR__desired | Where-Object __OZERO_DOLLAR__filter)
                    if (__OZERO_DOLLAR__actual -ne (__OZERO_DOLLAR__before -join ',') -and (-not __OZERO_DOLLAR__restore -or __OZERO_DOLLAR__actual -ne (__OZERO_DOLLAR__after -join ','))) {
                        throw 'Tunnel DNS changed externally'
                    }
                    __OZERO_DOLLAR__target = if (__OZERO_DOLLAR__restore) { __OZERO_DOLLAR__before } else { __OZERO_DOLLAR__after }
                    if (__OZERO_DOLLAR__actual -ne (__OZERO_DOLLAR__target -join ',')) {
                        __OZERO_DOLLAR__pending += [pscustomobject]@{ Row = __OZERO_DOLLAR__observed.Row; Addresses = [string[]]__OZERO_DOLLAR__target }
                    }
                }
                foreach (__OZERO_DOLLAR__change in __OZERO_DOLLAR__pending) {
                    if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__change.Addresses -or __OZERO_DOLLAR__change.Addresses.Count -eq 0) {
                        Set-DnsClientServerAddress -InputObject __OZERO_DOLLAR__change.Row -ResetServerAddresses -ErrorAction Stop
                    } else {
                        Set-DnsClientServerAddress -InputObject __OZERO_DOLLAR__change.Row -ServerAddresses __OZERO_DOLLAR__change.Addresses -ErrorAction Stop
                    }
                }
                Write-Output 'DNS_UPDATED'
                """,
            )

            private val GET_DNS = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__index = [int]__OZERO_DOLLAR__env:OZERO_INTERFACE_INDEX
                $READ_DNS_FAMILY
                __OZERO_DOLLAR__adapter = @(Get-NetAdapter -IncludeHidden | Where-Object { __OZERO_DOLLAR___.ifIndex -eq __OZERO_DOLLAR__index })
                if (__OZERO_DOLLAR__adapter.Count -ne 1) { throw 'Tunnel DNS interface was not unique' }
                foreach (__OZERO_DOLLAR__family in @('IPv4', 'IPv6')) {
                    __OZERO_DOLLAR__state = Get-OzeroDnsFamily __OZERO_DOLLAR__adapter[0] __OZERO_DOLLAR__index __OZERO_DOLLAR__family
                    __OZERO_DOLLAR__mode = if (__OZERO_DOLLAR__state.Configured.Count -eq 0) { 'AUTO' } else { 'STATIC' }
                    Write-Output ('DNS|{0}|{1}|{2}' -f __OZERO_DOLLAR__family, __OZERO_DOLLAR__mode, (__OZERO_DOLLAR__state.Effective -join ','))
                }
                """,
            )
            private fun powershell(template: String): String =
                template.trimIndent().replace("__OZERO_DOLLAR__", 36.toChar().toString())
        }
    }

}

private class RouteActivation(
    private val plan: RoutePlan,
    private val heldGuard: WindowsTransferableEgressGuard?,
    private val runner: WindowsRouteBackend,
    private val tunnelRoutes: List<IpNetwork>,
    private val bypassRoutes: List<IpNetwork>,
    private val fullTunnel: Boolean,
    private val needsEgressGuard: Boolean,
    private val permittedEgressInterfaceIndices: List<Int>,
    private val warpTelegramRoutes: List<WarpRouteTarget>,
    private val dnsRecoveryJournal: WindowsDnsRecoveryJournal?,
    private val acquireEgressGuard: (WindowsEgressGuardRequest) -> AutoCloseable,
    private val createLease: (List<RouteEntry>, WindowsRouteBackend, AutoCloseable?, AutoCloseable?) -> AutoCloseable,
) {
    private val addedRoutes = mutableListOf<RouteEntry>()
    private val upstreams = mutableListOf<UpstreamRoute>()
    private val plannedBypassRoutes = mutableListOf<RouteEntry>()
    private val plannedTunnelRoutes = mutableListOf<RouteEntry>()
    private val plannedWarpRoutes = mutableListOf<RouteEntry>()
    private var tunnelIfIndex = 0
    private var egressGuard: AutoCloseable? = heldGuard
    private var resumedGuard = false
    private var stagedGuardRequest: WindowsEgressGuardRequest? = null
    private var dnsLease: AutoCloseable? = null

    fun activate(): AutoCloseable {
        try {
            planBypassRoutes()
            tunnelIfIndex = upstreams.first().tunnelIfIndex
            planTunnelRoutes()
            planWarpRoutes()
            installGuard()
            installDns()
            plannedBypassRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            plannedTunnelRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            plannedWarpRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            verifyRoutes()
            if (heldGuard != null) {
                resumedGuard = true
                heldGuard.resume(checkNotNull(stagedGuardRequest))
            }
            return createLease(addedRoutes.toList(), runner, egressGuard, dnsLease)
        } catch (failure: Throwable) {
            handleFailure(failure)
        }
    }

    private fun planBypassRoutes() {
        for (network in bypassRoutes) {
            val upstream = runner.findRoute(plan.interfaceName, network.address.literal)
            if (upstream.tunnelIfIndex == upstream.interfaceIndex || !upstream.hardwareInterface) {
                throw RouteConfigurationException(
                    "Bypass endpoint " + network.address.literal +
                        " does not resolve through a physical upstream interface",
                )
            }
            val existing = runner.existingRoutes(network.prefix)
            if (existing.isNotEmpty() &&
                existing.any {
                    it.interfaceIndex != upstream.interfaceIndex || it.nextHop != upstream.nextHop
                }
            ) {
                throw RouteConfigurationException(
                    "Existing route for " + network.prefix + " conflicts with its upstream route",
                )
            }
            if (existing.isEmpty()) {
                plannedBypassRoutes += RouteEntry(
                    network.prefix,
                    upstream.interfaceIndex,
                    upstream.nextHop,
                    uniqueMetric(),
                )
            }
            upstreams += upstream
        }
    }

    private fun planTunnelRoutes() {
        if (tunnelIfIndex <= 0 || upstreams.any { it.tunnelIfIndex != tunnelIfIndex }) {
            throw RouteConfigurationException(
                "Windows tunnel adapter identity changed while taking the route snapshot",
            )
        }
        for (network in tunnelRoutes) {
            if (bypassRoutes.any { it.prefix == network.prefix }) {
                throw RouteConfigurationException(
                    "A tunnel route exactly matches a bypass endpoint route: " + network.prefix,
                )
            }
            val onLink = if (network.address.family == 4) IPV4_ON_LINK else IPV6_ON_LINK
            val existing = runner.existingRoutes(network.prefix)
            if (existing.isNotEmpty()) {
                if (existing.any { it.interfaceIndex != tunnelIfIndex || it.nextHop != onLink }) {
                    throw RouteConfigurationException(
                        "Existing route for " + network.prefix + " conflicts with the tunnel route",
                    )
                }
                continue
            }
            plannedTunnelRoutes += RouteEntry(network.prefix, tunnelIfIndex, onLink, uniqueMetric())
        }
    }

    private fun planWarpRoutes() {
        for (target in warpTelegramRoutes) {
            val existing = runner.existingRoutes(target.destinationPrefix)
            if (existing.isNotEmpty()) {
                if (existing.any { it.interfaceIndex != target.interfaceIndex || it.nextHop != IPV4_ON_LINK }) {
                    throw RouteConfigurationException(
                        "Existing route for ${target.destinationPrefix} conflicts with its WARP route",
                    )
                }
                continue
            }
            plannedWarpRoutes +=
                RouteEntry(target.destinationPrefix, target.interfaceIndex, IPV4_ON_LINK, uniqueMetric())
        }
    }

    private fun installGuard() {
        if (needsEgressGuard) {
            val guardRequest = WindowsEgressGuardRequest(
                tunnelInterfaceIndex = tunnelIfIndex,
                bypassEndpoints = bypassRoutes.mapIndexed { index, network ->
                    WindowsEgressGuard.BypassEndpoint(
                        network.address.literal,
                        upstreams[index].interfaceIndex,
                        upstreams[index].hardwareInterface,
                    )
                },
                ownedRoutes = (plannedBypassRoutes + plannedTunnelRoutes + plannedWarpRoutes).map { route ->
                    WindowsEgressGuard.OwnedRoute(
                        route.destinationPrefix,
                        route.interfaceIndex,
                        route.nextHop,
                        route.routeMetric,
                    )
                },
                protectedNetworks = if (plan.bypassLan && !fullTunnel) {
                    plan.tunnelRoutes +
                        if (plan.tunnelRoutes.none { RouteInputs.network(it).address.family == 6 }) {
                            // Fail closed for public IPv6 when the selected runtime has no IPv6 tunnel.
                            listOf("2000::/3")
                        } else {
                            emptyList()
                        }
                } else {
                    emptyList()
                },
                permittedEgressInterfaceIndices = permittedEgressInterfaceIndices,
                warpTelegramEndpoints = warpTelegramRoutes.map { target ->
                    WindowsEgressGuard.WarpTelegramEndpoint(
                        target.destinationPrefix.substringBeforeLast('/'),
                        target.interfaceIndex,
                    )
                },
                recoverRoute = { route ->
                    runner.removeRoute(
                        RouteEntry(
                            route.destinationPrefix,
                            route.interfaceIndex,
                            route.nextHop,
                            route.routeMetric,
                        ),
                    )
                },
            )
            if (heldGuard == null) {
                egressGuard = acquireEgressGuard(guardRequest)
            } else {
                heldGuard.stage(guardRequest)
                stagedGuardRequest = guardRequest
            }
        }
    }

    private fun installDns() {
        if (plan.dnsServers.isNotEmpty()) {
            dnsLease = try {
                WindowsDnsLease.install(
                    tunnelIfIndex, plan.dnsServers, runner, dnsRecoveryJournal, plan.interfaceName,
                )
            } catch (failure: RouteConfigurationException) {
                dnsLease = failure.pendingCleanup
                throw failure
            }
        }
    }

    private fun verifyRoutes() {
        warpTelegramRoutes.forEach { target ->
            val selected = runner.findRoute(plan.interfaceName, target.destinationPrefix.substringBeforeLast('/'))
            if (selected.interfaceIndex != target.interfaceIndex ||
                selected.tunnelIfIndex != tunnelIfIndex ||
                selected.selectedPrefix != target.destinationPrefix
            ) {
                throw RouteConfigurationException(
                    "Could not prove Telegram endpoint ${target.destinationPrefix} uses the WARP interface",
                )
            }
        }

        for ((index, network) in bypassRoutes.withIndex()) {
            val before = upstreams[index]
            val after = runner.findRoute(plan.interfaceName, network.address.literal)
            val upstreamChanged = after.interfaceIndex != before.interfaceIndex || after.nextHop != before.nextHop
            if (after.interfaceIndex == after.tunnelIfIndex || upstreamChanged || !after.hardwareInterface) {
                throw RouteConfigurationException(
                    "Could not prove bypass endpoint " + network.address.literal + " still uses its upstream route",
                )
            }
        }
    }

    private fun handleFailure(failure: Throwable): Nothing {
        if (heldGuard != null && resumedGuard) {
            try {
                heldGuard.hold()
            } catch (holdFailure: Throwable) {
                failure.addSuppressed(holdFailure)
                throw RouteConfigurationException(
                    "Windows route activation could not restore its guard; cleanup is retained for retry",
                    failure,
                    createLease(addedRoutes.toList(), runner, heldGuard, dnsLease),
                )
            }
        }
        val remainingRoutes = rollback(addedRoutes, runner, failure)
        if (remainingRoutes.isEmpty()) {
            try {
                dnsLease?.close()
                dnsLease = null
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            if (dnsLease == null && egressGuard != null && heldGuard == null) {
                try {
                    egressGuard?.close()
                    egressGuard = null
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
        }
        val guardNeedsCleanup = egressGuard != null && heldGuard == null
        if (remainingRoutes.isNotEmpty() || dnsLease != null || guardNeedsCleanup) {
            throw RouteConfigurationException(
                "Windows route activation failed and rollback is incomplete; cleanup is retained for retry",
                failure,
                createLease(remainingRoutes, runner, egressGuard, dnsLease),
            )
        }
        rethrowActivationFailure(failure)
    }

    private fun rethrowActivationFailure(failure: Throwable): Nothing {
        if (failure is RouteConfigurationException || failure is IllegalArgumentException) throw failure
        throw RouteConfigurationException(
            "Windows route activation failed and added routes were rolled back",
            failure,
        )
    }

    private fun addOwnedRoute(entry: RouteEntry, runner: WindowsRouteBackend, owned: MutableList<RouteEntry>) {
        // PowerShell may time out after New-NetRoute has already applied the route.
        owned += entry
        runner.addRoute(entry)
    }

    private fun rollback(
        entries: List<RouteEntry>,
        runner: WindowsRouteBackend,
        original: Throwable,
    ): List<RouteEntry> {
        val remaining = mutableListOf<RouteEntry>()
        entries.asReversed().forEach { entry ->
            runCatching { runner.removeRoute(entry) }.onFailure { failure ->
                original.addSuppressed(failure)
                remaining += entry
            }
        }
        return remaining
    }

    private fun uniqueMetric(): Int = ThreadLocalRandom.current().nextInt(10_000, 60_000)

    private companion object {
        const val IPV4_ON_LINK = "0.0.0.0"
        const val IPV6_ON_LINK = "::"
    }
}
