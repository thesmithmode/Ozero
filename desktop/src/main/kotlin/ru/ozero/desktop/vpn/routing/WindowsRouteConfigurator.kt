package ru.ozero.desktop.vpn.routing

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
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

class WindowsRouteConfigurator : RouteConfigurator {
    internal fun recoverOrphanedEgressGuard() {
        var runner: PowerShellRunner? = null
        WindowsEgressGuard.recoverOrphanedLease { route ->
            val activeRunner = runner ?: PowerShellRunner().also { runner = it }
            activeRunner.removeRoute(
                RouteEntry(route.destinationPrefix, route.interfaceIndex, route.nextHop, route.routeMetric),
            )
        }
    }

    override fun activate(plan: RoutePlan): AutoCloseable {
        require(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows route configurator can only run on Windows"
        }
        require(plan.fwmark == null) {
            "Windows route plans must not specify a Linux fwmark"
        }
        require(plan.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "Invalid Windows Wintun interface alias"
        }

        val tunnelRoutes = plan.tunnelRoutes.map(RouteInputs::network)
        val bypassRoutes = plan.bypassRoutes.map(RouteInputs::network)
        plan.addresses.forEach(RouteInputs::addressPrefix)
        require(bypassRoutes.all {
            it.prefix.substringAfterLast('/').toInt() == it.address.prefixBits
        }) {
            "Windows bypass routes must be numeric endpoint host routes (/32 or /128)"
        }

        val fullTunnel = WindowsRouteSafety.isFullTunnel(plan)
        if (!fullTunnel) recoverOrphanedEgressGuard()

        val runner = PowerShellRunner()
        val addedRoutes = mutableListOf<RouteEntry>()
        var egressGuard: AutoCloseable? = null
        try {
            val upstreams = mutableListOf<UpstreamRoute>()
            val plannedBypassRoutes = mutableListOf<RouteEntry>()
            for (network in bypassRoutes) {
                val upstream = runner.findRoute(plan.interfaceName, network.address.literal)
                if (upstream.tunnelIfIndex == upstream.interfaceIndex || !upstream.hardwareInterface) {
                    throw RouteConfigurationException(
                        "Bypass endpoint " + network.address.literal + " does not resolve through a physical upstream interface",
                    )
                }
                val existing = runner.existingRoutes(network.prefix)
                if (existing.isNotEmpty() && existing.any {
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

            val tunnelIfIndex = upstreams.first().tunnelIfIndex
            require(upstreams.all { it.tunnelIfIndex == tunnelIfIndex }) {
                "Windows tunnel adapter identity changed while taking the route snapshot"
            }

            val plannedTunnelRoutes = mutableListOf<RouteEntry>()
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

            if (fullTunnel) {
                egressGuard = WindowsEgressGuard.acquire(
                    tunnelInterfaceIndex = tunnelIfIndex,
                    bypassEndpoints = bypassRoutes.mapIndexed { index, network ->
                        WindowsEgressGuard.BypassEndpoint(
                            network.address.literal,
                            upstreams[index].interfaceIndex,
                            upstreams[index].hardwareInterface,
                        )
                    },
                    ownedRoutes = (plannedBypassRoutes + plannedTunnelRoutes).map { route ->
                        WindowsEgressGuard.OwnedRoute(
                            route.destinationPrefix,
                            route.interfaceIndex,
                            route.nextHop,
                            route.routeMetric,
                        )
                    },
                    recoverRoute = { route ->
                        runner.removeRoute(
                            RouteEntry(route.destinationPrefix, route.interfaceIndex, route.nextHop, route.routeMetric),
                        )
                    },
                )
            }

            plannedBypassRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }
            plannedTunnelRoutes.forEach { addOwnedRoute(it, runner, addedRoutes) }

            for ((index, network) in bypassRoutes.withIndex()) {
                val before = upstreams[index]
                val after = runner.findRoute(plan.interfaceName, network.address.literal)
                if (after.interfaceIndex == after.tunnelIfIndex ||
                    after.interfaceIndex != before.interfaceIndex ||
                    after.nextHop != before.nextHop ||
                    !after.hardwareInterface
                ) {
                    throw RouteConfigurationException(
                        "Could not prove bypass endpoint " + network.address.literal + " still uses its upstream route",
                    )
                }
            }

            return WindowsRouteLease(addedRoutes.toList(), runner, egressGuard)
        } catch (failure: Throwable) {
            val remainingRoutes = rollback(addedRoutes, runner, failure)
            if (remainingRoutes.isEmpty() && egressGuard != null) {
                try {
                    egressGuard?.close()
                    egressGuard = null
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
            if (remainingRoutes.isNotEmpty() || egressGuard != null) {
                throw RouteConfigurationException(
                    "Windows route activation failed and rollback is incomplete; cleanup is retained for retry",
                    failure,
                    WindowsRouteLease(remainingRoutes, runner, egressGuard),
                )
            }
            if (failure is RouteConfigurationException || failure is IllegalArgumentException) throw failure
            throw RouteConfigurationException("Windows route activation failed and added routes were rolled back", failure)
        }
    }

    private fun addOwnedRoute(entry: RouteEntry, runner: PowerShellRunner, owned: MutableList<RouteEntry>) {
        // PowerShell may time out after New-NetRoute has already applied the route.
        owned += entry
        runner.addRoute(entry)
    }

    private fun rollback(entries: List<RouteEntry>, runner: PowerShellRunner, original: Throwable): List<RouteEntry> {
        val remaining = mutableListOf<RouteEntry>()
        entries.asReversed().forEach { entry ->
            runCatching { runner.removeRoute(entry) }.onFailure { failure ->
                original.addSuppressed(failure)
                remaining += entry
            }
        }
        return remaining
    }

    private data class UpstreamRoute(
        val tunnelIfIndex: Int,
        val interfaceIndex: Int,
        val nextHop: String,
        val selectedPrefix: String,
        val hardwareInterface: Boolean,
    )

    private data class RouteEntry(
        val destinationPrefix: String,
        val interfaceIndex: Int,
        val nextHop: String,
        val routeMetric: Int,
    )

    private class WindowsRouteLease(
        private val entries: List<RouteEntry>,
        private val runner: PowerShellRunner,
        private val egressGuard: AutoCloseable?,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            val failures = mutableListOf<Throwable>()
            entries.asReversed().forEach { entry ->
                runCatching { runner.removeRoute(entry) }.onFailure(failures::add)
            }
            if (failures.isNotEmpty()) {
                val error = RouteConfigurationException(
                    "Failed to remove all routes owned by this Windows lease; WFP guard remains installed",
                    failures.first(),
                )
                failures.drop(1).forEach(error::addSuppressed)
                throw error
            }
            egressGuard?.close()
            closed = true
        }
    }

    private class PowerShellRunner {
        private val systemDirectory = resolveSystemDirectory()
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

        fun findRoute(interfaceName: String, address: String): UpstreamRoute {
            val output = run(
                FIND_ROUTE,
                mapOf("TUNNEL_ALIAS" to interfaceName, "REMOTE_IP" to address),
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

        fun existingRoutes(prefix: String): List<RouteEntry> {
            val output = run(EXISTING_ROUTES, mapOf("DESTINATION_PREFIX" to prefix))
            return output.lineSequence().mapNotNull { line ->
                val fields = line.split('|')
                if (fields.size != 4 || fields[0] != "ROUTE") return@mapNotNull null
                val interfaceIndex = fields[1].toIntOrNull()
                    ?: throw RouteConfigurationException("Invalid interface index in route snapshot")
                val nextHop = runCatching { RouteInputs.ip(fields[2]).literal }.getOrElse {
                    throw RouteConfigurationException("Existing route returned a non-numeric next hop", it)
                }
                val metric = fields[3].toIntOrNull()
                    ?: throw RouteConfigurationException("Invalid metric in route snapshot")
                if (interfaceIndex <= 0 || metric < 0) {
                    throw RouteConfigurationException("Invalid values in existing route snapshot")
                }
                RouteEntry(prefix, interfaceIndex, nextHop, metric)
            }.toList()
        }

        fun addRoute(entry: RouteEntry) {
            run(
                ADD_ROUTE,
                mapOf(
                    "DESTINATION_PREFIX" to entry.destinationPrefix,
                    "INTERFACE_INDEX" to entry.interfaceIndex.toString(),
                    "NEXT_HOP" to entry.nextHop,
                    "ROUTE_METRIC" to entry.routeMetric.toString(),
                ),
            )
        }

        fun removeRoute(entry: RouteEntry) {
            run(
                REMOVE_ROUTE,
                mapOf(
                    "DESTINATION_PREFIX" to entry.destinationPrefix,
                    "INTERFACE_INDEX" to entry.interfaceIndex.toString(),
                    "NEXT_HOP" to entry.nextHop,
                    "ROUTE_METRIC" to entry.routeMetric.toString(),
                ),
            )
        }

        private fun run(script: String, environment: Map<String, String>): String {
            val hardenedScript = "\u0024env:PSModulePath = \u0024env:OZERO_TRUSTED_PS_MODULE_PATH\r\n" + script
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
                builder.start()
            } catch (failure: IOException) {
                throw RouteConfigurationException("Could not start Windows PowerShell", failure)
            }
            val outputFuture = CompletableFuture.supplyAsync {
                process.inputStream.reader(StandardCharsets.UTF_8).use(::readBoundedOutput)
            }
            try {
                if (!process.waitFor(COMMAND_TIMEOUT.seconds, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                    outputFuture.cancel(true)
                    throw RouteConfigurationException("Windows route command timed out")
                }
            } catch (failure: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw RouteConfigurationException("Windows route command was interrupted", failure)
            }

            val output = runCatching { outputFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("").trim()
            if (process.exitValue() != 0) {
                val detail = if (output.isEmpty()) "" else ": " + output.take(MAX_OUTPUT_CHARS)
                throw RouteConfigurationException(
                    "Windows route command failed with status " + process.exitValue() + detail,
                )
            }
            return output
        }

        private fun resolveSystemDirectory(): Path {
            val kernel32 = try {
                NativeLibrary.getInstance("kernel32")
            } catch (failure: Throwable) {
                throw RouteConfigurationException("Cannot load kernel32 to resolve Windows system directory", failure)
            }
            try {
                val bufferSize = SYSTEM_DIRECTORY_BUFFER_CHARS
                val buffer = Memory(bufferSize.toLong() * 2L)
                buffer.clear()
                val length = kernel32.getFunction("GetSystemDirectoryW", Function.ALT_CONVENTION)
                    .invokeInt(arrayOf(buffer, bufferSize))
                if (length <= 0 || length >= bufferSize) {
                    throw RouteConfigurationException("GetSystemDirectoryW did not return a valid system directory")
                }
                val directory = Path.of(buffer.getWideString(0L))
                if (!directory.isAbsolute || !Files.isDirectory(directory)) {
                    throw RouteConfigurationException("GetSystemDirectoryW returned an invalid system directory")
                }
                return directory
            } catch (failure: RouteConfigurationException) {
                throw failure
            } catch (failure: Throwable) {
                throw RouteConfigurationException("Cannot resolve Windows system directory", failure)
            }
        }

        private fun readBoundedOutput(reader: Reader): String {
            val retained = StringBuilder()
            val buffer = CharArray(1024)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                val remaining = MAX_OUTPUT_CHARS - retained.length
                if (remaining > 0) retained.append(buffer, 0, minOf(count, remaining))
            }
            return retained.toString()
        }

        companion object {
            private const val MAX_OUTPUT_CHARS = 4096
            private const val SYSTEM_DIRECTORY_BUFFER_CHARS = 32_768
            private val COMMAND_TIMEOUT = Duration.ofSeconds(12)

            private val FIND_ROUTE = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__adapter = Get-NetAdapter -Name __OZERO_DOLLAR__env:OZERO_TUNNEL_ALIAS -ErrorAction Stop | Select-Object -First 1
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__adapter) { throw 'Tunnel adapter not found' }
                if (__OZERO_DOLLAR__adapter.Status -ne 'Up') { throw 'Tunnel adapter is not up' }
                __OZERO_DOLLAR__found = Find-NetRoute -RemoteIPAddress __OZERO_DOLLAR__env:OZERO_REMOTE_IP -ErrorAction Stop
                __OZERO_DOLLAR__route = __OZERO_DOLLAR__found.NetRoute | Select-Object -First 1
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__route) {
                    __OZERO_DOLLAR__route = __OZERO_DOLLAR__found | Where-Object { __OZERO_DOLLAR___.PSObject.Properties['InterfaceIndex'] } | Select-Object -First 1
                }
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__route) { throw 'No upstream route found for endpoint' }
                __OZERO_DOLLAR__upstreamAdapter = Get-NetAdapter -InterfaceIndex __OZERO_DOLLAR__route.InterfaceIndex -ErrorAction Stop | Select-Object -First 1
                if (__OZERO_DOLLAR__null -eq __OZERO_DOLLAR__upstreamAdapter) { throw 'Upstream interface not found' }
                Write-Output ('ROUTE|{0}|{1}|{2}|{3}|{4}|{5}' -f __OZERO_DOLLAR__adapter.ifIndex, __OZERO_DOLLAR__route.InterfaceIndex, __OZERO_DOLLAR__route.NextHop, __OZERO_DOLLAR__route.DestinationPrefix, __OZERO_DOLLAR__route.RouteMetric, [bool]__OZERO_DOLLAR__upstreamAdapter.HardwareInterface)
                """,
            )

            private val EXISTING_ROUTES = powershell(
                """
                __OZERO_DOLLAR__ErrorActionPreference = 'Stop'
                __OZERO_DOLLAR__routes = @(Get-NetRoute -DestinationPrefix __OZERO_DOLLAR__env:OZERO_DESTINATION_PREFIX -PolicyStore ActiveStore -ErrorAction SilentlyContinue)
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
                __OZERO_DOLLAR__matches = @(Get-NetRoute -DestinationPrefix __OZERO_DOLLAR__env:OZERO_DESTINATION_PREFIX -InterfaceIndex ([int]__OZERO_DOLLAR__env:OZERO_INTERFACE_INDEX) -NextHop __OZERO_DOLLAR__env:OZERO_NEXT_HOP -RouteMetric ([int]__OZERO_DOLLAR__env:OZERO_ROUTE_METRIC) -PolicyStore ActiveStore -ErrorAction SilentlyContinue)
                if (__OZERO_DOLLAR__matches.Count -gt 0) {
                    Remove-NetRoute -InputObject __OZERO_DOLLAR__matches[0] -Confirm:__OZERO_DOLLAR__false -ErrorAction Stop
                }
                Write-Output 'REMOVED'
                """,
            )

            private fun powershell(template: String): String =
                template.trimIndent().replace("__OZERO_DOLLAR__", 36.toChar().toString())
        }
    }

    private fun uniqueMetric(): Int = ThreadLocalRandom.current().nextInt(10_000, 60_000)

    private companion object {
        const val IPV4_ON_LINK = "0.0.0.0"
        const val IPV6_ON_LINK = "::"
    }
}
