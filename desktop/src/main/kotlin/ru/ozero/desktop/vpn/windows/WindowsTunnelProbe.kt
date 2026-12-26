package ru.ozero.desktop.vpn.windows

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.allowsProbe
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.WindowsDnsOwner
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator

/** Read-only identity of a particular service-owned tunnel and its DNS configuration. */
internal data class WindowsProbePath(
    val interfaceName: String,
    val interfaceIndex: Int,
    val interfaceLuid: Long,
    val source: Inet4Address,
    val dnsOwner: WindowsDnsOwner,
    val dns: WindowsDnsSnapshot,
) {
    override fun toString(): String = "WindowsProbePath(<redacted>)"
}

internal interface WindowsTunnelProbeEnvironment {
    fun capture(): Pair<WindowsProbePath, WindowsInterfaceCounters>?
    fun route(path: WindowsProbePath, address: InetAddress): Boolean
    fun resolve(path: WindowsProbePath, host: String): InetAddress?
    suspend fun request(
        path: WindowsProbePath,
        host: String,
        address: InetAddress,
        endpoint: String,
    ): LinuxPolicyProbeResult?
}

/** Requires the same service lease, interface, DNS, routes and bidirectional traffic around one TLS request. */
internal class WindowsTunnelProbe(private val environment: WindowsTunnelProbeEnvironment) {
    suspend fun verify(policy: DesktopRoutingPolicy, engineId: String): LinuxPolicyProbeResult = try {
        withTimeoutOrNull(45_000) { verifyWithinBudget(policy, engineId) } ?: unavailable()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        unavailable()
    }

    private suspend fun verifyWithinBudget(policy: DesktopRoutingPolicy, engineId: String): LinuxPolicyProbeResult {
        val endpoints = DesktopInternetVerifier.DEFAULT_ENDPOINTS.filter { endpoint ->
            policy.allowsProbe(java.net.URI(endpoint).host, engineId)
        }
        if (endpoints.isEmpty()) return unavailable("Правила маршрутизации не позволяют проверить текущий движок.")
        val before = environment.capture() ?: return unavailable()
        for (endpoint in endpoints) {
            currentCoroutineContext().ensureActive()
            val host = java.net.URI(endpoint).host
            val dnsAddresses = (before.first.dns.ipv4 + before.first.dns.ipv6).map { InetAddress.getByName(it) }
            if (dnsAddresses.isEmpty()) return unavailable()
            for (dnsAddress in dnsAddresses) {
                currentCoroutineContext().ensureActive()
                if (!environment.route(before.first, dnsAddress)) return unavailable()
            }
            val address = environment.resolve(before.first, host) ?: continue
            if (!environment.route(before.first, address)) continue
            val result = environment.request(before.first, host, address, endpoint)
            if (result !is LinuxPolicyProbeResult.Verified) continue
            val after = environment.capture() ?: return unavailable()
            val same = before.first == after.first && before.second.interfaceLuid == after.second.interfaceLuid &&
                before.second.interfaceIndex == after.second.interfaceIndex &&
                after.second.inOctets > before.second.inOctets && after.second.outOctets > before.second.outOctets
            if (!same) return unavailable()
            for (dnsAddress in dnsAddresses) {
                currentCoroutineContext().ensureActive()
                if (!environment.route(after.first, dnsAddress)) return unavailable()
            }
            if (!environment.route(after.first, address)) return unavailable()
            return result
        }
        return unavailable()
    }

    private fun unavailable(message: String = "Не удалось подтвердить доступ в интернет через туннель Windows.") =
        LinuxPolicyProbeResult.Unavailable(message)
}

/** Captures only an explicit active service lease; it never discovers or adopts another lease. */
internal class WindowsTunnelProbePath(
    private val verifyLease: () -> String,
    private val expectedInterface: String,
    private val expectedDns: List<String>,
    private val backend: WindowsRouteConfigurator.PowerShellRunner = WindowsRouteConfigurator.PowerShellRunner(),
    private val counters: (String) -> WindowsInterfaceCounters? = WindowsIpHelperCounters::read,
) {
    fun capture(): Pair<WindowsProbePath, WindowsInterfaceCounters>? = runCatching {
        if (verifyLease() != expectedInterface) return null
        val sample = counters(expectedInterface) ?: return null
        if (sample.interfaceIndex <= 0 || sample.interfaceLuid <= 0 || sample.inOctets < 0 || sample.outOctets < 0) {
            return null
        }
        val network = NetworkInterface.getByIndex(sample.interfaceIndex) ?: return null
        if (!network.isUp) return null
        val addresses = network.inetAddresses.asSequence().filterIsInstance<Inet4Address>()
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }.toList()
        val source = addresses.singleOrNull() ?: return null
        val owner = backend.owner(sample.interfaceIndex, expectedInterface)
        val dns = backend.snapshot(sample.interfaceIndex)
        if (!windowsProbeDnsMatches(expectedDns, dns)) return null
        val finalSample = counters(expectedInterface) ?: return null
        if (verifyLease() != expectedInterface || backend.owner(sample.interfaceIndex, expectedInterface) != owner ||
            finalSample.interfaceIndex != sample.interfaceIndex || finalSample.interfaceLuid != sample.interfaceLuid
        ) return null
        WindowsProbePath(expectedInterface, sample.interfaceIndex, sample.interfaceLuid, source, owner, dns) to
            finalSample
    }.getOrNull()

    fun route(path: WindowsProbePath, address: InetAddress): Boolean = runCatching {
        val selected = backend.findRoute(path.interfaceName, address.hostAddress)
        selected.tunnelIfIndex == path.interfaceIndex && selected.interfaceIndex == path.interfaceIndex &&
            !selected.hardwareInterface
    }.getOrDefault(false)
}

/** Compare numeric DNS addresses across families, retaining the lease's exact server set. */
internal fun windowsProbeDnsMatches(expected: List<String>, actual: WindowsDnsSnapshot): Boolean = runCatching {
    if (expected.isEmpty() || actual.ipv4.isEmpty() || actual.ipv4Automatic ||
        (actual.ipv6.isNotEmpty() && actual.ipv6Automatic)
    ) return false
    val expectedAddresses = expected.map { InetAddress.getByName(RouteInputs.ip(it).literal) }
    val servers = (actual.ipv4 + actual.ipv6).map { InetAddress.getByName(RouteInputs.ip(it).literal) }
    servers.size == expectedAddresses.size && servers.toSet() == expectedAddresses.toSet() &&
        servers.none { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isMulticastAddress }
}.getOrDefault(false)
