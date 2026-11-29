package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Windows ActiveStore route leases implemented with static PowerShell scripts and environment inputs. */
class WindowsRouteConfigurator : RouteConfigurator {
    override fun activate(
        interfaceName: String,
        socksHost: String,
        routes: List<String>,
        mark: Int?,
    ): AutoCloseable {
        val (ifName, socks, networks) = RouteInputs.validate(interfaceName, socksHost, routes)
        require(ifName.length <= 128 && ifName.none { it == '\\r' || it == '\\n' || it == '|' }) {
            "Invalid Windows interface alias"
        }
        if (mark != null) throw RouteConfigurationException("Windows route leases do not support Linux fwmarks")
        val runner = PowerShellRunner()
        val upstream = runner.findRoute(ifName, socks.literal)
        if (upstream.tunnelIfIndex == upstream.upstreamIfIndex) {
            throw RouteConfigurationException("SOCKS upstream already resolves through the tunnel interface")
        }
        val undo = mutableListOf<RouteEntry>()

        try {
            val socksPrefix = socks.hostPrefix()
            val existingBypass = runner.existingRoutes(socksPrefix)
            if (existingBypass.isEmpty()) {
                val bypass = RouteEntry(
                    destinationPrefix = socksPrefix,
                    interfaceIndex = upstream.upstreamIfIndex,
                    nextHop = upstream.nextHop,
                    routeMetric = BYPASS_METRIC,
                )
                runner.addRoute(bypass)
                undo += bypass
            } else if (existingBypass.any {
                    it.interfaceIndex != upstream.upstreamIfIndex || it.nextHop != upstream.nextHop
                }) {
                throw RouteConfigurationException("An exact SOCKS host route exists with a different next hop; refusing to replace it")
            }

            for (network in networks) {
                if (network.prefix == socksPrefix) {
                    throw RouteConfigurationException("A tunnel route exactly matches the SOCKS host; bypass cannot be guaranteed")
                }
                val nextHop = if (network.address.family == 4) IPV4_ON_LINK else IPV6_ON_LINK
                val existing = runner.existingRoutes(network.prefix)
                if (existing.isNotEmpty()) {
                    if (existing.all { it.interfaceIndex == upstream.tunnelIfIndex && it.nextHop == nextHop }) continue
                    throw RouteConfigurationException("Route ${network.prefix} already exists; refusing to replace or shadow it")
                }
                val route = RouteEntry(network.prefix, upstream.tunnelIfIndex, nextHop, TUNNEL_METRIC)
                runner.addRoute(route)
                undo += route
            }

            val after = runner.findRoute(ifName, socks.literal)
            if (after.upstreamIfIndex == upstream.tunnelIfIndex ||
                after.upstreamIfIndex != upstream.upstreamIfIndex ||
                after.nextHop != upstream.nextHop
            ) {
                throw RouteConfigurationException("Could not prove the SOCKS upstream still bypasses the tunnel")
            }
            return WindowsRouteLease(undo, runner)
        } catch (failure: Throwable) {
            rollback(undo, runner, failure)
            if (failure is RouteConfigurationException || failure is IllegalArgumentException) throw failure
            throw RouteConfigurationException("Windows route activation failed safely and was rolled back", failure)
        }
    }

    private fun rollback(entries: List<RouteEntry>, runner: PowerShellRunner, original: Throwable) {
        entries.asReversed().forEach { entry -> runCatching { runner.removeRoute(entry) }.onFailure(original::addSuppressed) }
    }

    private data class UpstreamRoute(
        val tunnelIfIndex: Int,
        val upstreamIfIndex: Int,
        val nextHop: String,
        val selectedPrefix: String,
    )

    private data class RouteEntry(
        val destinationPrefix: String,
        val interfaceIndex: Int,
        val nextHop: String,
        val routeMetric: Int,
    )

    private class WindowsRouteLease(private val entries: List<RouteEntry>, private val runner: PowerShellRunner) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val failures = mutableListOf<Throwable>()
            entries.asReversed().forEach { entry -> runCatching { runner.removeRoute(entry) }.onFailure(failures::add) }
            if (failures.isNotEmpty()) {
                val error = RouteConfigurationException("Failed to restore all Windows route state; ${failures.size} rollback operation(s) failed", failures.first())
                failures.drop(1).forEach(error::addSuppressed)
                throw error
            }
        }
    }

    private class PowerShellRunner {
        private val executable: Path = run {
            val root = System.getenv("SystemRoot")
                ?: throw RouteConfigurationException("SystemRoot is unavailable; cannot run Windows route configuration")
            Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").also {
                if (!Files.isRegularFile(it)) throw RouteConfigurationException("Windows PowerShell was not found")
            }
        }

        fun findRoute(interfaceName: String, socksIp: String): UpstreamRoute {
            val output = run(
                FIND_ROUTE,
                mapOf("TUNNEL_ALIAS" to interfaceName, "SOCKS_IP" to socksIp),
            )
            val values = output.lineSequence().firstOrNull { it.startsWith("ROUTE|") }
                ?.split('|') ?: throw RouteConfigurationException("PowerShell did not return a Windows route snapshot")
            if (values.size != 6) throw RouteConfigurationException("Windows route snapshot had an invalid shape")
            val tunnelIfIndex = values[1].toIntOrNull() ?: throw RouteConfigurationException("Invalid tunnel interface index")
            val upstreamIfIndex = values[2].toIntOrNull() ?: throw RouteConfigurationException("Invalid upstream interface index")
            val metric = values[5].toIntOrNull() ?: throw RouteConfigurationException("Invalid upstream route metric")
            if (metric < 0) throw RouteConfigurationException("Invalid upstream route metric")
            return UpstreamRoute(tunnelIfIndex, upstreamIfIndex, values[3], values[4])
        }

        fun existingRoutes(prefix: String): List<RouteEntry> {
            val output = run(EXISTING_ROUTES, mapOf("DESTINATION_PREFIX" to prefix))
            return output.lineSequence().mapNotNull { line ->
                val values = line.split('|')
                if (values.size != 4 || values[0] != "ROUTE") return@mapNotNull null
                RouteEntry(
                    destinationPrefix = prefix,
                    interfaceIndex = values[1].toIntOrNull() ?: throw RouteConfigurationException("Invalid interface index in route snapshot"),
                    nextHop = values[2],
                    routeMetric = values[3].toIntOrNull() ?: throw RouteConfigurationException("Invalid metric in route snapshot"),
                )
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
            val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_16LE))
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
            environment.forEach { (name, value) -> builder.environment()["OZERO_$name"] = value }
            val process = try {
                builder.start()
            } catch (failure: IOException) {
                throw RouteConfigurationException("Could not start Windows PowerShell", failure)
            }
            val outputFuture = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
            if (!process.waitFor(COMMAND_TIMEOUT.seconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
                outputFuture.cancel(true)
                throw RouteConfigurationException("Windows route command timed out; lease activation was refused")
            }
            val output = runCatching { outputFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("").trim()
            if (process.exitValue() != 0) {
                throw RouteConfigurationException("Windows route command failed (${process.exitValue()}): ${output.take(400)}")
            }
            return output
        }

        companion object {
            private val COMMAND_TIMEOUT = Duration.ofSeconds(12)
            private val FIND_ROUTE = """
                ${'$'}ErrorActionPreference = 'Stop'
                ${'$'}adapter = Get-NetAdapter -Name ${'$'}env:OZERO_TUNNEL_ALIAS -ErrorAction Stop | Select-Object -First 1
                if (${'$'}null -eq ${'$'}adapter) { throw 'Tunnel adapter not found' }
                if (${'$'}adapter.Status -ne 'Up') { throw 'Tunnel adapter is not up' }
                ${'$'}found = Find-NetRoute -RemoteIPAddress ${'$'}env:OZERO_SOCKS_IP -ErrorAction Stop
                ${'$'}route = ${'$'}found.NetRoute
                if (${'$'}null -eq ${'$'}route) { ${'$'}route = ${'$'}found | Where-Object { ${'$'}_.PSObject.Properties['InterfaceIndex'] } | Select-Object -First 1 }
                if (${'$'}null -eq ${'$'}route) { throw 'No upstream route found for SOCKS endpoint' }
                Write-Output ('ROUTE|{0}|{1}|{2}|{3}|{4}' -f ${'$'}adapter.ifIndex, ${'$'}route.InterfaceIndex, ${'$'}route.NextHop, ${'$'}route.DestinationPrefix, ${'$'}route.RouteMetric)
            """.trimIndent()

            private val EXISTING_ROUTES = """
                ${'$'}ErrorActionPreference = 'Stop'
                ${'$'}routes = @(Get-NetRoute -DestinationPrefix ${'$'}env:OZERO_DESTINATION_PREFIX -PolicyStore ActiveStore -ErrorAction SilentlyContinue)
                if (${'$'}routes.Count -eq 0) { Write-Output 'NONE' }
                foreach (${'$'}route in ${'$'}routes) {
                    Write-Output ('ROUTE|{0}|{1}|{2}' -f ${'$'}route.InterfaceIndex, ${'$'}route.NextHop, ${'$'}route.RouteMetric)
                }
            """.trimIndent()

            private val ADD_ROUTE = """
                ${'$'}ErrorActionPreference = 'Stop'
                ${'$'}null = New-NetRoute -DestinationPrefix ${'$'}env:OZERO_DESTINATION_PREFIX -InterfaceIndex ([int]${'$'}env:OZERO_INTERFACE_INDEX) -NextHop ${'$'}env:OZERO_NEXT_HOP -RouteMetric ([int]${'$'}env:OZERO_ROUTE_METRIC) -PolicyStore ActiveStore -ErrorAction Stop
                Write-Output 'ADDED'
            """.trimIndent()

            private val REMOVE_ROUTE = """
                ${'$'}ErrorActionPreference = 'Stop'
                ${'$'}matches = @(Get-NetRoute -DestinationPrefix ${'$'}env:OZERO_DESTINATION_PREFIX -InterfaceIndex ([int]${'$'}env:OZERO_INTERFACE_INDEX) -NextHop ${'$'}env:OZERO_NEXT_HOP -RouteMetric ([int]${'$'}env:OZERO_ROUTE_METRIC) -PolicyStore ActiveStore -ErrorAction SilentlyContinue)
                foreach (${'$'}route in ${'$'}matches) { Remove-NetRoute -InputObject ${'$'}route -Confirm:${'$'}false -ErrorAction Stop }
                Write-Output 'REMOVED'
            """.trimIndent()

            private const val BYPASS_METRIC = 1
            private const val TUNNEL_METRIC = 1
            private const val IPV4_ON_LINK = "0.0.0.0"
            private const val IPV6_ON_LINK = "::"
        }
    }
}
