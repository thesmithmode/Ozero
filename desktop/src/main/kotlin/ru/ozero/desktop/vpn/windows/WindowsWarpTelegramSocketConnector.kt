package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.engines.warp.WarpTargetSocketConnection
import ru.ozero.desktop.engines.warp.WarpTargetSocketConnector
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.routing.UpstreamRoute
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

internal fun requireWindowsWarpTelegramRouteSelection(
    interfaceName: String,
    endpointAddress: String,
    selected: UpstreamRoute,
) {
    require(interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
        "WARP Telegram route interface is invalid"
    }
    val endpoint = ru.ozero.desktop.vpn.routing.RouteInputs.ip(endpointAddress)
    require(endpoint.family == 4 && TelegramDestination.resolve(endpoint.literal, 443) != null) {
        "WARP Telegram route endpoint is outside the allowlist"
    }
    require(
        selected.tunnelIfIndex > 0 &&
            selected.interfaceIndex == selected.tunnelIfIndex &&
            selected.selectedPrefix == "${endpoint.literal}/32",
    ) {
        "The exact Telegram endpoint route no longer selects the WARP interface"
    }
}

internal class WindowsWarpTelegramSocketConnector(
    private val interfaceName: String,
    private val findAdapter: (String) -> Adapter? = { name ->
        NetworkInterface.getByName(name)?.let { Adapter(it.name, it.index, it.inetAddresses.asSequence()) }
    },
    private val routeVerifier: () -> (String, String) -> UpstreamRoute = {
        WindowsRouteConfigurator()::verifyWarpTelegramRoute
    },
    private val createSocket: () -> Socket = { Socket() },
    private val permitFlow: (WindowsEgressGuard.WarpTelegramFlow) -> AutoCloseable = {
        WindowsNetworkBrokerClient.shared.permitWarpTelegramFlow(it)
    },
) : WarpTargetSocketConnector {
    internal class Adapter(val name: String, val index: Int, val addresses: Sequence<InetAddress>)

    override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
        val remote = target.address ?: throw IOException("WARP Telegram target must be resolved")
        val remoteAddress = remote.hostAddress.substringBefore('%')
        if (remote !is Inet4Address ||
            target.port != TELEGRAM_WSS_PORT ||
            TelegramDestination.resolve(remoteAddress, target.port) == null
        ) {
            throw IOException("WARP socket connector only permits allowlisted Telegram IPv4 TCP/443")
        }

        val networkInterface = findAdapter(interfaceName)
            ?: throw IOException("The planned WARP adapter is unavailable")
        val localAddress = networkInterface.addresses
            .filterIsInstance<Inet4Address>()
            .firstOrNull { address ->
                !address.isAnyLocalAddress &&
                    !address.isLoopbackAddress &&
                    !address.isLinkLocalAddress &&
                    !address.isMulticastAddress
            } ?: throw IOException("The planned WARP adapter has no usable IPv4 address")

        val verifyRoute = routeVerifier()
        val selectedBeforeConnect = verifyRoute(interfaceName, remoteAddress)
        requireWindowsWarpTelegramRouteSelection(interfaceName, remoteAddress, selectedBeforeConnect)
        val socket = createSocket()
        var flowLease: AutoCloseable? = null
        try {
            // On Windows SO_REUSEADDR=false maps to an exclusive local bind; the WFP tuple
            // permit cannot be claimed by a second local process while this socket is open.
            bindExclusiveSocket(socket, InetSocketAddress(localAddress, 0))
            val flow = WindowsEgressGuard.WarpTelegramFlow(
                interfaceName = networkInterface.name,
                interfaceIndex = networkInterface.index,
                localAddress = localAddress.hostAddress.substringBefore('%'),
                localPort = socket.localPort,
                remoteAddress = remoteAddress,
            )
            val activeFlowLease = permitFlow(flow)
            flowLease = activeFlowLease
            socket.connect(target, timeoutMillis)
            val selectedAfterConnect = verifyRoute(interfaceName, remoteAddress)
            requireWindowsWarpTelegramRouteSelection(interfaceName, remoteAddress, selectedAfterConnect)
            return WarpTargetSocketConnection(target, socket, activeFlowLease).also { flowLease = null }
        } catch (failure: Throwable) {
            flowLease?.let { lease -> runCatching(lease::close).onFailure(failure::addSuppressed) }
            runCatching(socket::close).onFailure(failure::addSuppressed)
            if (failure is IOException) throw failure
            throw IOException("The exact WARP Telegram flow could not be connected", failure)
        }
    }

    internal fun bindExclusiveSocket(socket: Socket, localAddress: InetSocketAddress) {
        socket.reuseAddress = false
        socket.bind(localAddress)
    }

    private companion object {
        const val TELEGRAM_WSS_PORT = 443
    }
}
