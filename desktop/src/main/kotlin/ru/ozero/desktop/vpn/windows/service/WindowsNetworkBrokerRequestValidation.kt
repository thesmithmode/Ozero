package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Request

internal object WindowsNetworkBrokerRequestValidation {
    fun validateHevRequest(request: Request.StartHev) {
        require(request.autoProtected || request.guardToken == null) { "HEV guard requires Auto protection" }
        require(request.guardToken != request.leaseId) { "HEV guard identity must be distinct" }
        require(request.proxyPort in 1..65_535) { "HEV SOCKS port is invalid" }
        val proxy = runCatching { RouteInputs.ip(request.proxyHost) }.getOrNull()
        require(proxy != null && (proxy.family == 4 && proxy.literal.startsWith("127.") || proxy.literal == "::1")) {
            "HEV SOCKS endpoint must be a numeric loopback address"
        }
        require(request.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "HEV interface name is outside the reserved Ozero namespace"
        }
        require(request.mtu in 576..9000) { "HEV tunnel MTU is invalid" }
        require(RouteInputs.ip(request.ipv4Address).family == 4) { "HEV IPv4 address is invalid" }
        require(request.ipv6Address == null || RouteInputs.ip(request.ipv6Address).family == 6) {
            "HEV IPv6 address is invalid"
        }
        require(
            request.wintunRingCapacityBytes in 131_072L..67_108_864L &&
                request.wintunRingCapacityBytes and (request.wintunRingCapacityBytes - 1L) == 0L,
        ) {
            "HEV Wintun ring capacity is invalid"
        }
        require(request.startupGraceMillis in 0L..5_000L) { "HEV startup grace is invalid" }
        require(request.routePlan.fwmark == null && request.routePlan.interfaceName == request.interfaceName) {
            "HEV route plan must own the same Ozero interface"
        }
    }

    fun validateDirectRequest(request: Request.StartDirect) {
        require(
            request.leaseId != request.classifierId &&
                request.flowId != request.leaseId &&
                request.flowId != request.classifierId,
        ) { "Direct identities must be distinct" }
        require(
            request.identity.uiPort in 1..65_535 &&
                request.identity.classifierPort in 1..65_535 &&
                request.destination.port in 1..65_535,
        ) { "Direct socket port is invalid" }
        require(
            if (request.destination.transport == WindowsDirectTransport.UDP) {
                request.identity.classifierUdpPort?.let { it in 1..65_535 } == true
            } else {
                request.identity.classifierUdpPort == null
            },
        ) { "Direct datagram identity is invalid" }
        val destination = RouteInputs.ip(request.destination.address)
        require(destination.literal == request.destination.address) {
            "Direct destination is not a canonical IP literal"
        }
    }
}
