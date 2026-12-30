package ru.ozero.desktop.vpn.routing

import ru.ozero.enginewarp.WarpConfig
import java.util.UUID

/** Resolves a WARP peer before tunnel activation and builds the route lease for its AllowedIPs. */
data class DesktopWarpRoutePlan(
    val interfaceName: String,
    val config: WarpConfig,
    val routePlan: RoutePlan,
    val upstreamHosts: List<String>,
    val peerEndpointCandidates: List<String> = emptyList(),
)

object DesktopWarpRoutePlanFactory {
    fun create(
        config: WarpConfig,
        linux: Boolean,
        bypassLan: Boolean = false,
        egressOnly: Boolean = false,
        ipv6Enabled: Boolean = true,
        interfaceName: String = newInterfaceName(),
    ): DesktopWarpRoutePlan = createWithResolver(
        config, UpstreamBypassResolver(), Options(linux, bypassLan, egressOnly, ipv6Enabled, interfaceName),
    )

    internal data class Options(
        val linux: Boolean,
        val bypassLan: Boolean = false,
        val egressOnly: Boolean = false,
        val ipv6Enabled: Boolean = true,
        val interfaceName: String = newInterfaceName(),
    )

    internal fun createWithResolver(
        config: WarpConfig,
        resolver: UpstreamBypassResolver,
        options: Options,
    ): DesktopWarpRoutePlan {
        val linux = options.linux
        val bypassLan = options.bypassLan
        val egressOnly = options.egressOnly
        val ipv6Enabled = options.ipv6Enabled
        val interfaceName = options.interfaceName
        require(!egressOnly || !bypassLan) { "WARP egress targets cannot own LAN routing policy" }
        if (!linux && !egressOnly) {
            require(WindowsRouteSafety.supportsStandaloneWarp(config, ipv6Enabled, bypassLan)) {
                "Windows WARP requires a tunnel address and complete AllowedIPs for each routed IP family."
            }
        }
        val (peerHost, peerPort) = parseEndpoint(config.peerEndpoint)
        val resolvedRoutes = resolvePeer(peerHost, ipv6Enabled, resolver)
        // The helper admits at most this many fallback peers. Keep the route lease and
        // later policy attachment bound to precisely the same numeric set.
        val bypassRoutes = if (linux) resolvedRoutes.take(MAX_PEER_CANDIDATES) else resolvedRoutes
        require(bypassRoutes.isNotEmpty()) { "The WARP peer endpoint did not resolve." }
        val resolvedPeer = bypassRoutes.first().substringBeforeLast('/')
        val endpointHost = if (resolvedPeer.contains(':')) "[$resolvedPeer]" else resolvedPeer
        val dnsServers = config.dnsServers.map { RouteInputs.ip(it).literal }.distinct()
            .filter { ipv6Enabled || ':' !in it }
        require(dnsServers.isNotEmpty() && dnsServers.size <= MAX_DNS_SERVERS) {
            "The WARP profile must contain supported DNS servers."
        }
        val resolvedConfig = config.copy(
            peerEndpoint = "$endpointHost:$peerPort",
            interfaceAddressV6 = if (ipv6Enabled) config.interfaceAddressV6 else "",
            allowedIps = config.allowedIps.filter { ipv6Enabled || ':' !in it },
            dnsServers = dnsServers,
        )

        val addresses = listOfNotNull(
            config.interfaceAddressV4.takeIf(String::isNotBlank),
            resolvedConfig.interfaceAddressV6.takeIf(String::isNotBlank),
        )
        require(addresses.isNotEmpty()) { "The WARP profile has no tunnel address." }
        val configuredRoutes = resolvedConfig.allowedIps.flatMap(::expandDefaultRoute).distinct()
        if (egressOnly) {
            require(routedAddresses(resolvedConfig, configuredRoutes, ipv6Enabled).isNotEmpty()) {
                "WARP egress targets require complete peer routes for IPv4 or IPv6"
            }
        }
        val routes = tunnelRoutes(configuredRoutes, linux, bypassLan, egressOnly)
        require(routes.isNotEmpty() || egressOnly) { "The WARP profile has no allowed routes." }

        // Match the 14-character Wintun alias limit enforced by the Windows route backend.
        require(interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "The Windows WARP tunnel name is invalid."
        }
        val routePlan = RoutePlan(
            interfaceName = interfaceName,
            addresses = addresses,
            mtu = config.mtu,
            fwmark = if (linux) REQUIRED_FWMARK else null,
            tunnelRoutes = routes,
            bypassRoutes = bypassRoutes,
            bypassLan = bypassLan,
            egressOnly = egressOnly,
        )
        return DesktopWarpRoutePlan(
            interfaceName = interfaceName,
            config = resolvedConfig,
            routePlan = routePlan,
            upstreamHosts = if (linux) {
                bypassRoutes.map { it.substringBeforeLast('/') }
            } else {
                (listOf(peerHost) + bypassRoutes.map { it.substringBeforeLast('/') }).distinct()
            },
            peerEndpointCandidates = peerCandidates(linux, peerHost, peerPort, bypassRoutes),
        )
    }

    private fun tunnelRoutes(
        configuredRoutes: List<String>,
        linux: Boolean,
        bypassLan: Boolean,
        egressOnly: Boolean,
    ): List<String> {
        return if (egressOnly) {
            emptyList()
        } else if (bypassLan && !linux) {
            // Complete peer coverage was checked before substituting the public-unicast routes.
            DesktopLanRoutePolicy.tunnelRoutes(configuredRoutes.any { ':' in it })
        } else if (bypassLan) {
            val ipv4Full = configuredRoutes.containsAll(listOf("0.0.0.0/1", "128.0.0.0/1"))
            val ipv6Full = configuredRoutes.containsAll(listOf("::/1", "8000::/1"))
            require(ipv4Full) { "LAN bypass requires a WARP profile with a full IPv4 route." }
            DesktopLanRoutePolicy.tunnelRoutes(ipv6Full)
        } else {
            configuredRoutes
        }
    }

    private fun peerCandidates(linux: Boolean, host: String, port: Int, routes: List<String>): List<String> {
        if (!linux || runCatching { RouteInputs.ip(host) }.isSuccess) return emptyList()
        return routes.take(MAX_PEER_CANDIDATES).map { route ->
            val address = route.substringBeforeLast('/')
            (if (':' in address) "[$address]" else address) + ":$port"
        }.takeIf { it.size > 1 }.orEmpty()
    }

    fun egressAddresses(config: WarpConfig, ipv6Enabled: Boolean): List<String> =
        routedAddresses(
            config,
            config.allowedIps.filter { ipv6Enabled || ':' !in it }.flatMap(::expandDefaultRoute),
            ipv6Enabled,
        )

    internal fun resolvePeer(
        host: String,
        ipv6Enabled: Boolean,
        resolver: UpstreamBypassResolver = UpstreamBypassResolver(),
    ): List<String> = resolver.resolve(listOf(host), ipv6Enabled)

    private fun routedAddresses(
        config: WarpConfig,
        routes: List<String>,
        ipv6Enabled: Boolean,
    ): List<String> = listOfNotNull(
        config.interfaceAddressV4.takeIf { it.isNotBlank() && routes.containsAll(IPV4_FULL) },
        config.interfaceAddressV6.takeIf { ipv6Enabled && it.isNotBlank() && routes.containsAll(IPV6_FULL) },
    )

    private fun expandDefaultRoute(value: String): List<String> {
        val route = RouteInputs.network(value)
        val prefixLength = route.prefix.substringAfterLast('/').toInt()
        return when {
            route.address.family == 4 && prefixLength == 0 ->
                listOf("0.0.0.0/1", "128.0.0.0/1")
            route.address.family == 6 && prefixLength == 0 ->
                listOf("::/1", "8000::/1")
            else -> listOf(route.prefix)
        }
    }

    internal fun parseEndpoint(value: String): Pair<String, Int> {
        require(value.isNotBlank() && value == value.trim()) { "The WARP peer endpoint is invalid." }
        val host: String
        val portText: String
        if (value.startsWith('[')) {
            val closing = value.indexOf(']')
            require(closing > 1 && value.getOrNull(closing + 1) == ':') {
                "The WARP peer endpoint is invalid."
            }
            host = value.substring(1, closing)
            portText = value.substring(closing + 2)
        } else {
            val separator = value.lastIndexOf(':')
            require(separator > 0 && value.indexOf(':') == separator) {
                "The WARP peer endpoint is invalid."
            }
            host = value.substring(0, separator)
            portText = value.substring(separator + 1)
        }
        require(host.isNotBlank() && host.none(Char::isWhitespace)) {
            "The WARP peer endpoint is invalid."
        }
        val port = portText.toIntOrNull()
        require(port != null && port in 1..65_535) { "The WARP peer endpoint port is invalid." }
        return host to port
    }

    private fun newInterfaceName() = "ozero" + UUID.randomUUID().toString().replace("-", "").take(9)

    private const val MAX_PEER_CANDIDATES = 4
    private const val REQUIRED_FWMARK = 438
    private const val MAX_DNS_SERVERS = 8
    private val IPV4_FULL = setOf("0.0.0.0/1", "128.0.0.0/1")
    private val IPV6_FULL = setOf("::/1", "8000::/1")
}
