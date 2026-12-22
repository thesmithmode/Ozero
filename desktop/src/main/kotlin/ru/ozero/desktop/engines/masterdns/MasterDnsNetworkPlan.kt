package ru.ozero.desktop.engines.masterdns

import java.net.InetAddress
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver

/** Runtime-only resolver list and exact bypass routes for the same endpoints. */
internal data class MasterDnsNetworkPlan(val resolvers: List<String>, val upstreamHosts: List<String>)

internal fun masterDnsNetworkPlan(
    resolvers: List<String>,
    ipv6Enabled: Boolean,
    resolveHost: (String, Boolean) -> List<String> = ::resolveMasterDnsHost,
): MasterDnsNetworkPlan {
    val accepted = mutableListOf<String>()
    val hosts = linkedSetOf<String>()
    for (entry in resolvers) {
        val value = entry.trim()
        if (value.isEmpty() || value.startsWith("#")) continue
        val host = masterDnsEndpointHost(value)
        if (!RoutingHostname.isNumericCandidate(host.substringBefore('/'))) {
            val addresses = masterDnsResolveEndpoint(value, host, ipv6Enabled, resolveHost)
            accepted += addresses
            hosts += addresses.map(::masterDnsEndpointHost)
        } else {
            val address = RouteInputs.ip(host.substringBefore('/'))
            if (!ipv6Enabled && address.family == 6) continue
            accepted += value
            hosts += masterDnsEndpointAddresses(host)
        }
        require(hosts.size <= RoutePlan.MAX_PLAN_ENTRIES) { "Too many MasterDNS resolver addresses" }
    }
    require(hosts.isNotEmpty()) { "No MasterDNS resolver is available for the enabled IP families" }
    return MasterDnsNetworkPlan(accepted, hosts.toList())
}

private fun resolveMasterDnsHost(host: String, ipv6Enabled: Boolean): List<String> =
    UpstreamBypassResolver(ipv4Only = !ipv6Enabled).resolve(listOf(host), ipv6Enabled)
        .map { it.substringBeforeLast('/') }

private fun masterDnsResolveEndpoint(
    value: String,
    host: String,
    ipv6Enabled: Boolean,
    resolveHost: (String, Boolean) -> List<String>,
): List<String> {
    require(!value.startsWith('[') && RoutingHostname.isValidAscii(host.removeSuffix("."))) {
        "Invalid MasterDNS resolver hostname"
    }
    val suffix = value.substring(host.length)
    val addresses = runCatching { resolveHost(host, ipv6Enabled) }.getOrElse {
        throw IllegalArgumentException("Could not securely resolve MasterDNS resolver")
    }.map { RouteInputs.ip(it) }.filter { ipv6Enabled || it.family == 4 }.distinctBy { it.literal }
    require(addresses.isNotEmpty()) { "No compatible MasterDNS resolver address" }
    return addresses.map { address ->
        val literal = address.literal
        if (address.family == 6 && suffix.isNotEmpty()) "[$literal]$suffix" else literal + suffix
    }
}

private fun masterDnsEndpointHost(value: String): String {
    if (value.startsWith('[')) {
        val end = value.indexOf(']')
        require(end > 1) { "Invalid MasterDNS resolver address" }
        val suffix = value.substring(end + 1)
        require(suffix.isEmpty() || (suffix.startsWith(':') && validPort(suffix.drop(1)))) {
            "Invalid MasterDNS resolver port"
        }
        return value.substring(1, end)
    }
    if (value.count { it == ':' } == 1) {
        val port = value.substringAfter(':')
        require(validPort(port)) { "Invalid MasterDNS resolver port" }
        return value.substringBefore(':')
    }
    return value
}

private fun validPort(value: String): Boolean =
    value.isNotEmpty() && value.all { it in '0'..'9' } && (value.toIntOrNull() ?: 0) in 1..65535

private fun masterDnsEndpointAddresses(host: String): List<String> {
    if ('/' !in host) return listOf(RouteInputs.ip(host).literal)
    val network = RouteInputs.network(host)
    val prefix = network.prefix.substringAfter('/').toInt()
    val remaining = network.address.prefixBits - prefix
    require(remaining <= 8) { "MasterDNS resolver range exceeds the bypass route limit" }
    val start = InetAddress.getByName(network.prefix.substringBefore('/')).address
    return (0 until (1 shl remaining)).map { offset ->
        val bytes = start.copyOf()
        var carry = offset
        for (index in bytes.indices.reversed()) {
            val value = (bytes[index].toInt() and 0xff) + carry
            bytes[index] = value.toByte()
            carry = value ushr 8
        }
        RouteInputs.ip(InetAddress.getByAddress(bytes).hostAddress).literal
    }
}
