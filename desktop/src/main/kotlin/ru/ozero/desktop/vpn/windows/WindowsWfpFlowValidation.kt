package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.DirectFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.UnderlayFlow
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.IPPROTO_TCP
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.IPPROTO_UDP

private fun isGlobalUnicast(value: String): Boolean =
    WindowsEgressGuardValidation.isGlobalUnicast(value, ::windowsAddressMatchesPrefix)

internal fun validateUnderlayFlow(flow: UnderlayFlow, tunnelInterfaceIndex: Int) = with(flow) {
    require(interfaceIndex > 0 && interfaceIndex != tunnelInterfaceIndex) {
        "Underlay flow must use a physical interface outside the tunnel"
    }
    require(protocol == IPPROTO_TCP && remotePort == 443) {
        "Underlay flow must use TCP port 443"
    }
    require(localPort in 1..65_535) { "Underlay flow local port is invalid" }
    require(remotePort in 1..65_535) { "Underlay flow remote port is invalid" }
    val local = RouteInputs.ip(localAddress)
    val remote = RouteInputs.ip(remoteAddress)
    require(local.literal == localAddress && remote.literal == remoteAddress) {
        "Underlay flow addresses must be canonical numeric literals"
    }
    require(local.family == 4 && remote.family == 4) {
        "Windows underlay currently accepts only verified IPv4 endpoints"
    }
    val localInet = java.net.InetAddress.getByName(local.literal)
    require(
        !localInet.isAnyLocalAddress &&
            !localInet.isLoopbackAddress &&
            !localInet.isLinkLocalAddress &&
            !localInet.isMulticastAddress
    ) { "Underlay flow local address is not a physical unicast address" }
    require(isGlobalUnicast(remote.literal)) {
        "Underlay flow remote address must be globally routable"
    }
}

internal fun validateDirectFlow(flow: DirectFlow, tunnelInterfaceIndex: Int) = with(flow) {
    require(interfaceIndex > 0 && interfaceIndex != tunnelInterfaceIndex)
    require(localPort in 1..65_535 && remotePort in 1..65_535)
    require(protocol == IPPROTO_TCP || protocol == IPPROTO_UDP)
    val local = RouteInputs.ip(localAddress)
    val remote = RouteInputs.ip(remoteAddress)
    require(local.family == remote.family)
    require(local.literal == localAddress && remote.literal == remoteAddress)
    val localInet = java.net.InetAddress.getByName(local.literal)
    val routableSource = !localInet.isAnyLocalAddress && !localInet.isLoopbackAddress
    val unicastSource = !localInet.isLinkLocalAddress && !localInet.isMulticastAddress
    require(routableSource && unicastSource)
    require(isGlobalUnicast(remote.literal))
}
