package ru.ozero.enginewarp

import ru.ozero.enginescore.TunSpec

internal fun warpTunSpec(cfg: WarpConfig, ipv6EnabledProvider: () -> Boolean): TunSpec? {
    val v4Addr = cfg.interfaceAddressV4.substringBefore('/').takeIf { it.isNotBlank() }
        ?: return null
    val v4Prefix = cfg.interfaceAddressV4.substringAfter('/', missingDelimiterValue = "32")
        .toIntOrNull() ?: 32
    val ipv6Allowed = cfg.interfaceAddressV6.isNotBlank() && ipv6EnabledProvider()
    val v6Addr = if (ipv6Allowed) {
        cfg.interfaceAddressV6.substringBefore('/').takeIf { it.isNotBlank() }
    } else {
        EngineWarp.WARP_IPV6_BLACKHOLE_ADDRESS
    }
    val v6Prefix = cfg.interfaceAddressV6.substringAfter('/', missingDelimiterValue = "128")
        .toIntOrNull() ?: 128
    val allowedV4 = cfg.allowedIps.filter { it.isIpv4Cidr() }
    val allowedV6 = cfg.allowedIps.filter { it.isIpv6Cidr() && ipv6Allowed }
    val routeAllV4 = allowedV4.any { it.isFullTunnelV4() }
    val routeAllV6 = v6Addr != null && (!ipv6Allowed || allowedV6.any { it.isFullTunnelV6() })
    return TunSpec(
        sessionName = "WARP",
        mtu = cfg.mtu,
        blocking = true,
        ipv4Address = v4Addr,
        ipv4PrefixLength = v4Prefix,
        dnsServers = cfg.dnsServers.filter { ipv6Allowed || !it.contains(':') },
        allowFamilyV4 = true,
        allowFamilyV6 = v6Addr != null,
        ipv6Address = v6Addr,
        ipv6PrefixLength = if (ipv6Allowed) v6Prefix else EngineWarp.WARP_IPV6_BLACKHOLE_PREFIX,
        excludeRfc1918 = false,
        routeAllV4 = routeAllV4,
        routeAllV6 = routeAllV6,
        routeCidrsV4 = if (routeAllV4) emptyList() else allowedV4,
        routeCidrsV6 = if (routeAllV6) emptyList() else allowedV6,
    )
}

private fun String.isIpv4Cidr(): Boolean = '/' in this && ':' !in this

private fun String.isIpv6Cidr(): Boolean = '/' in this && ':' in this

private fun String.isFullTunnelV4(): Boolean = trim() == "0.0.0.0/0"

private fun String.isFullTunnelV6(): Boolean = trim() == "::/0"
