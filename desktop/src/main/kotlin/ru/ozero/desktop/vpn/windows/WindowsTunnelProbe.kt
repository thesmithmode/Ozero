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
        val dns = (before.first.dns.ipv4 + before.first.dns.ipv6).map { InetAddress.getByName(it) }
        if (dns.isEmpty()) return unavailable()
        for (endpoint in endpoints) {
            currentCoroutineContext().ensureActive()
            val result = verifyEndpoint(endpoint, before, dns)
            if (result != null) return result
        }
        return unavailable()
    }

    private suspend fun verifyEndpoint(
        endpoint: String,
        before: Pair<WindowsProbePath, WindowsInterfaceCounters>,
        dns: List<InetAddress>,
    ): LinuxPolicyProbeResult? {
        if (!routesThrough(before.first, dns)) return unavailable()
        val host = java.net.URI(endpoint).host
        val address = environment.resolve(before.first, host) ?: return null
        if (!environment.route(before.first, address)) return null
        val result = environment.request(before.first, host, address, endpoint)
        if (result !is LinuxPolicyProbeResult.Verified) return null
        val after = environment.capture() ?: return unavailable()
        if (!samePathWithTraffic(before, after)) return unavailable()
        if (!routesThrough(after.first, dns)) return unavailable()
        return if (environment.route(after.first, address)) result else unavailable()
    }

    private suspend fun routesThrough(path: WindowsProbePath, addresses: List<InetAddress>): Boolean {
        for (address in addresses) {
            currentCoroutineContext().ensureActive()
            if (!environment.route(path, address)) return false
        }
        return true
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
        if (!sample.validForProof()) return null
        val network = NetworkInterface.getByIndex(sample.interfaceIndex) ?: return null
        if (!network.isUp) return null
        val addresses = network.inetAddresses.asSequence().filterIsInstance<Inet4Address>()
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }.toList()
        val source = addresses.singleOrNull() ?: return null
        val owner = backend.owner(sample.interfaceIndex, expectedInterface)
        val dns = backend.snapshot(sample.interfaceIndex)
        if (!windowsProbeDnsMatches(expectedDns, dns)) return null
        val finalSample = counters(expectedInterface) ?: return null
        val sameOwner = backend.owner(sample.interfaceIndex, expectedInterface) == owner
        if (verifyLease() != expectedInterface || !sameOwner || !finalSample.sameIdentity(sample)) {
            return null
        }
        WindowsProbePath(expectedInterface, sample.interfaceIndex, sample.interfaceLuid, source, owner, dns) to
            finalSample
    }.getOrNull()

    fun route(path: WindowsProbePath, address: InetAddress): Boolean = runCatching {
        val selected = backend.findRoute(path.interfaceName, address.hostAddress)
        selected.tunnelIfIndex == path.interfaceIndex &&
            selected.interfaceIndex == path.interfaceIndex &&
            !selected.hardwareInterface
    }.getOrDefault(false)
}

/** Compare numeric DNS addresses across families, retaining the lease's exact server set. */
internal fun windowsProbeDnsMatches(expected: List<String>, actual: WindowsDnsSnapshot): Boolean = runCatching {
    if (expected.isEmpty() || actual.ipv4.isEmpty() || actual.ipv4Automatic) return false
    if (actual.ipv6.isNotEmpty() && actual.ipv6Automatic) return false
    val expectedAddresses = expected.map { InetAddress.getByName(RouteInputs.ip(it).literal) }
    val servers = (actual.ipv4 + actual.ipv6).map { InetAddress.getByName(RouteInputs.ip(it).literal) }
    servers.size == expectedAddresses.size &&
        servers.toSet() == expectedAddresses.toSet() &&
        servers.none(::invalidProbeDnsAddress)
}.getOrDefault(false)

private fun invalidProbeDnsAddress(address: InetAddress): Boolean =
    address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        isSpecialProbeDnsAddress(address)

private fun isSpecialProbeDnsAddress(address: InetAddress): Boolean =
    address.isLinkLocalAddress || address.isMulticastAddress

private fun WindowsInterfaceCounters.validForProof(): Boolean =
    interfaceIndex > 0 && interfaceLuid > 0 && hasValidOctets()

private fun WindowsInterfaceCounters.hasValidOctets(): Boolean = inOctets >= 0 && outOctets >= 0

private fun WindowsInterfaceCounters.sameIdentity(other: WindowsInterfaceCounters): Boolean =
    interfaceIndex == other.interfaceIndex && interfaceLuid == other.interfaceLuid

private fun samePathWithTraffic(
    before: Pair<WindowsProbePath, WindowsInterfaceCounters>,
    after: Pair<WindowsProbePath, WindowsInterfaceCounters>,
): Boolean = before.first == after.first &&
    before.second.sameIdentity(after.second) &&
    after.second.transferredBothDirectionsSince(before.second)

private fun WindowsInterfaceCounters.transferredBothDirectionsSince(before: WindowsInterfaceCounters): Boolean =
    inOctets > before.inOctets && outOctets > before.outOctets
