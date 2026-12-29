package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.engines.warp.isScopedWarpTargetAddress
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.BypassEndpoint
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.OwnedRoute
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.WarpTelegramEndpoint

internal object WindowsEgressGuardValidation {
    fun validateRequest(
        tunnelInterfaceIndex: Int,
        bypassEndpoints: List<BypassEndpoint>,
        ownedRoutes: List<OwnedRoute>,
        protectedNetworks: List<String>,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) {
        require(tunnelInterfaceIndex > 0) { "Invalid Windows tunnel interface index" }
        require(bypassEndpoints.isNotEmpty()) { "Windows WFP guard requires explicit upstream endpoint bypasses" }
        require(bypassEndpoints.size <= WindowsEgressGuardLimits.MAX_FILTERS / 2) {
            "Too many Windows upstream endpoint bypasses"
        }
        require(ownedRoutes.size <= WindowsEgressGuardLimits.MAX_ROUTES) {
            "Too many Windows routes for crash recovery metadata"
        }
        require(protectedNetworks.size <= WindowsEgressGuardLimits.MAX_FILTERS / 2) {
            "Too many protected Windows route prefixes"
        }
        require(warpTelegramEndpoints.size <= WindowsEgressGuardLimits.MAX_FILTERS / 2) {
            "Too many WARP scoped endpoint routes"
        }
        protectedNetworks.forEach { prefix ->
            val network = RouteInputs.network(prefix)
            require(network.prefix == prefix) { "Protected WFP route prefix must be canonical" }
        }
        val normalizedBypasses = bypassEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address) { "WFP endpoint address must be canonical numeric IP" }
            require(endpoint.interfaceIndex > 0 && endpoint.interfaceIndex != tunnelInterfaceIndex) {
                "WFP endpoint must use a physical upstream interface"
            }
            require(endpoint.hardwareInterface) { "WFP endpoint upstream interface is not verified as hardware-backed" }
            "${address.family}:${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedBypasses.size == normalizedBypasses.distinct().size) {
            "Duplicate Windows WFP endpoint/interface bypass"
        }
        validateWarpTelegramEndpoints(tunnelInterfaceIndex, warpTelegramEndpoints)
        ownedRoutes.forEach { route ->
            val network = RouteInputs.network(route.destinationPrefix)
            val nextHop = RouteInputs.ip(route.nextHop)
            require(network.prefix == route.destinationPrefix) { "Recovery route prefix must be canonical" }
            require(route.interfaceIndex > 0 && route.routeMetric >= 0) { "Invalid owned route recovery tuple" }
            require(network.address.family == nextHop.family) { "Owned route recovery tuple has mixed IP families" }
        }
    }

    fun validateWarpTelegramEndpoints(
        tunnelInterfaceIndex: Int,
        warpTelegramEndpoints: List<WarpTelegramEndpoint>,
    ) {
        require(tunnelInterfaceIndex > 0) { "Invalid Windows tunnel interface index" }
        val normalizedWarpEndpoints = warpTelegramEndpoints.map { endpoint ->
            val address = RouteInputs.ip(endpoint.address)
            require(address.literal == endpoint.address && address.family == 4) {
                "WARP scoped endpoint must be a canonical IPv4 literal"
            }
            require(isScopedWarpTargetAddress(address.literal, 443)) {
                "WARP scoped endpoint is outside the allowlist"
            }
            require(endpoint.interfaceIndex > 0) {
                "WARP scoped endpoint route must use a valid WARP adapter"
            }
            "${address.literal}:${endpoint.interfaceIndex}"
        }
        require(normalizedWarpEndpoints.size == normalizedWarpEndpoints.distinct().size) {
            "Duplicate WARP scoped endpoint/interface route"
        }
        require(warpTelegramEndpoints.map(WarpTelegramEndpoint::interfaceIndex).distinct().size <= 1) {
            "WARP scoped endpoints must use one selected adapter"
        }
    }

    fun isGlobalUnicast(value: String, matchesPrefix: (ByteArray, String) -> Boolean): Boolean {
        val address = java.net.InetAddress.getByName(value)
        val bytes = address.address
        if (bytes.size == 16) {
            val first = bytes[0].toInt() and 0xFF
            return first and 0xE0 == 0x20 &&
                !(
                    bytes[0] == 0x20.toByte() &&
                        bytes[1] == 0x01.toByte() &&
                        bytes[2] == 0x0D.toByte() &&
                        bytes[3] == 0xB8.toByte()
                    )
        }
        return listOf(
            "0.0.0.0/8",
            "10.0.0.0/8",
            "100.64.0.0/10",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.0.0.0/24",
            "192.0.2.0/24",
            "192.88.99.0/24",
            "192.168.0.0/16",
            "198.18.0.0/15",
            "198.51.100.0/24",
            "203.0.113.0/24",
            "224.0.0.0/4",
            "240.0.0.0/4",
        ).none { prefix -> matchesPrefix(bytes, prefix) }
    }
}
