package ru.ozero.desktop.vpn.routing

import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig

object DesktopRoutePlanFactory {
    fun create(
        tunnelConfig: HevSocksTunnelConfig,
        upstreamHosts: List<String>,
        bypassLan: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): RoutePlan {
        val osName = System.getProperty("os.name").orEmpty()
        val fwmark = when {
            osName.startsWith("Linux", ignoreCase = true) -> 438
            osName.startsWith("Windows", ignoreCase = true) -> null
            else -> throw RouteConfigurationException("Routing is not supported on this operating system")
        }
        val tunnelHasIpv6 = ipv6Enabled && tunnelConfig.ipv6Address != null
        val tunnelRoutes = if (bypassLan) {
            DesktopLanRoutePolicy.tunnelRoutes(tunnelHasIpv6)
        } else {
            buildList {
                add("0.0.0.0/1")
                add("128.0.0.0/1")
                if (tunnelHasIpv6) {
                    add("::/1")
                    add("8000::/1")
                }
            }
        }
        val addresses = buildList {
            add("${tunnelConfig.ipv4Address}/32")
            tunnelConfig.ipv6Address?.takeIf { ipv6Enabled }?.let { add("$it/128") }
        }

        return RoutePlan(
            interfaceName = tunnelConfig.interfaceName,
            addresses = addresses,
            mtu = tunnelConfig.mtu,
            fwmark = fwmark,
            tunnelRoutes = tunnelRoutes,
            bypassLan = bypassLan,
            // ByeDPI has no fixed upstream endpoint; Linux routes its marked sockets through main.
            bypassRoutes = if (upstreamHosts.isEmpty() && fwmark == RoutePlan.MARKED_PROXY_FWMARK) {
                emptyList()
            } else {
                UpstreamBypassResolver().resolve(upstreamHosts, ipv6Enabled)
            },
        )
    }
}
