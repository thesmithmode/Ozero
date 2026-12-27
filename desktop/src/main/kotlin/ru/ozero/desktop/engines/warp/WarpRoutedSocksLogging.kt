package ru.ozero.desktop.engines.warp

import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.RoutePath

internal fun createLoggedWarpSocksServer(
    routeActive: () -> Boolean,
    targetConnector: WarpTargetSocketConnector?,
    ipv4Only: Boolean,
): WarpRoutedSocksServer = WarpRoutedSocksServer(
    routeActive,
    warpTargetSocketConnector = targetConnector,
    // Scoped connectors are IPv4-only; full relay advertises its own egress capability.
    ipv4Only = ipv4Only,
    onConfirmedWarpUdp = { recordWarpRoute(RouteNetwork.UDP) },
    onConfirmedWarpTcp = { recordWarpRoute(RouteNetwork.TCP) },
)

private fun recordWarpRoute(network: RouteNetwork) {
    RouteLogs.buffer.record(network, RoutePath.PROXY, RouteOutbound.WARP)
}

internal fun confirmScopedWarpTcp(connector: WarpTargetSocketConnector?, onConfirmed: () -> Unit) {
    if (connector != null) runCatching { onConfirmed() }
}
