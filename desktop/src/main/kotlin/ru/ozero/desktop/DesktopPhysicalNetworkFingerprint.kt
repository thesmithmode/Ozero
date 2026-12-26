package ru.ozero.desktop

import java.net.NetworkInterface
import java.time.Duration
import java.util.Collections
import org.json.JSONArray
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.windows.BoundedProcessOutput

/** Physical links, addresses and default gateways; Ozero tunnel interfaces are excluded. */
internal object DesktopPhysicalNetworkFingerprint {
    fun currentForPolicy(osName: String = System.getProperty("os.name").orEmpty()): List<String>? = runCatching {
        val interfaces = physicalInterfaces()
        val routes = when {
            osName.startsWith("Linux", ignoreCase = true) -> linuxDefaultRoutes()
            osName.startsWith("Windows", ignoreCase = true) -> windowsDefaultRoutes()
            else -> emptyList()
        }
        (interfaces + routes).sorted()
    }.getOrNull()

    internal fun parseLinuxDefaultRoutes(output: String, family: String): List<String> {
        val routes = JSONArray(output)
        return (0 until routes.length()).mapNotNull { index ->
            val route = routes.getJSONObject(index)
            val destination = route.optString("dst", "default")
            val device = route.optString("dev")
            if (destination != "default" || device.isBlank() || isOzeroInterface(device)) {
                null
            } else {
                listOf(
                    "linux",
                    family,
                    route.optString("table", "main"),
                    device,
                    route.optString("gateway"),
                    route.optString("metric"),
                ).joinToString(":")
            }
        }.sorted()
    }

    internal fun parseWindowsDefaultRoutes(output: String): List<String> {
        val routes = JSONArray(output)
        return (0 until routes.length()).mapNotNull { index ->
            val route = routes.getJSONObject(index)
            val alias = route.optString("interfaceAlias")
            if (!route.optBoolean("hardwareInterface") || alias.isBlank() || isOzeroInterface(alias)) {
                null
            } else {
                listOf(
                    "windows",
                    route.optString("addressFamily"),
                    route.optString("interfaceIndex"),
                    alias,
                    route.optString("nextHop"),
                    route.optString("routeMetric"),
                ).joinToString(":")
            }
        }.sorted()
    }

    private fun physicalInterfaces(): List<String> {
        val availableInterfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        val physical = Collections.list(availableInterfaces).filterNot {
            isExcludedPhysicalInterface(it)
        }
        return physical.mapNotNull { network ->
            if (!network.isUp) return@mapNotNull null
            val hardwareAddress = network.hardwareAddress?.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                .orEmpty()
            val addresses = Collections.list(network.inetAddresses).map { it.hostAddress }.sorted().joinToString(",")
            "link:${network.name}:${network.displayName.orEmpty()}:$hardwareAddress:$addresses"
        }
    }

    private fun isExcludedPhysicalInterface(network: NetworkInterface): Boolean {
        if (network.isLoopback) return true
        if (network.isVirtual) return true
        if (isOzeroInterface(network.name)) return true
        return isOzeroInterface(network.displayName.orEmpty())
    }

    private fun linuxDefaultRoutes(): List<String> {
        val executable = DesktopVpnRoutes.linuxIpExecutable()
        return listOf("-4", "-6").flatMap { family ->
            val output = BoundedProcessOutput.run(
                { ProcessBuilder(executable, "-j", family, "route", "show", "default").start() },
                3_000,
                32_768,
                timeoutMessage = "Linux physical route fingerprint timed out.",
            )
            parseLinuxDefaultRoutes(output, family)
        }
    }

    private fun windowsDefaultRoutes(): List<String> {
        val output = WindowsRouteConfigurator.PowerShellRunner().run(
            WINDOWS_DEFAULT_ROUTE_SNAPSHOT,
            emptyMap(),
            timeout = Duration.ofSeconds(3),
        )
        return parseWindowsDefaultRoutes(output)
    }

    internal fun isOzeroInterface(name: String): Boolean = name.startsWith("ozero", ignoreCase = true)

    private val WINDOWS_DEFAULT_ROUTE_SNAPSHOT = """
        ${'$'}routes = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop | Where-Object {
            ${'$'}_.DestinationPrefix -in @('0.0.0.0/0', '::/0')
        } | ForEach-Object {
            ${'$'}adapter = Get-NetAdapter -InterfaceIndex ${'$'}_.InterfaceIndex -ErrorAction SilentlyContinue
            if (${'$'}adapter -and ${'$'}adapter.HardwareInterface) {
                [PSCustomObject]@{
                    addressFamily = [string]${'$'}_.AddressFamily
                    interfaceIndex = [int]${'$'}_.InterfaceIndex
                    interfaceAlias = [string]${'$'}adapter.Name
                    nextHop = [string]${'$'}_.NextHop
                    routeMetric = [int]${'$'}_.RouteMetric
                    hardwareInterface = [bool]${'$'}adapter.HardwareInterface
                }
            }
        })
        ConvertTo-Json -InputObject ${'$'}routes -Compress -Depth 2
    """.trimIndent()
}

/** Session-scoped comparison invalidates WARP when physical links, addresses or gateways change. */
internal class DesktopWarpPhysicalNetworkGuard {
    private var generation: Long? = null
    private var baseline: List<String>? = null

    @Synchronized
    fun sessionChanged(sessionGeneration: Long?, current: List<String>?): Boolean {
        if (sessionGeneration == null) {
            generation = null
            baseline = null
            return false
        }
        if (generation != sessionGeneration) {
            generation = sessionGeneration
            baseline = current
            return current == null
        }
        return false
    }

    @Synchronized
    fun networkChanged(sessionGeneration: Long?, current: List<String>?): Boolean {
        if (sessionGeneration == null || generation != sessionGeneration) return false
        val previous = baseline ?: return true
        return current == null || current != previous
    }
}

/** Session observations and both network-change sources compare the same private fingerprint. */
internal class DesktopWarpNetworkObserver(
    private val activeGeneration: () -> Long?,
    private val markChanged: (Long) -> Boolean,
    private val fingerprint: suspend () -> List<String>?,
) {
    private val guard = DesktopWarpPhysicalNetworkGuard()

    suspend fun observeSession(generation: Long?) {
        if (generation == null) {
            guard.sessionChanged(null, null)
            return
        }
        val current = fingerprint()
        if (activeGeneration() != generation) return
        if (guard.sessionChanged(generation, current)) markChanged(generation)
    }

    suspend fun recheck() {
        val generation = activeGeneration() ?: return
        val current = fingerprint()
        if (activeGeneration() != generation) return
        if (guard.networkChanged(generation, current)) markChanged(generation)
    }
}
