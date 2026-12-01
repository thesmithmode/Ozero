package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.engines.warp.WarpTargetSocketConnection
import ru.ozero.desktop.engines.warp.WarpTargetSocketConnector
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

internal class WindowsWarpTelegramSocketConnector(
    private val warpInterfaceName: String,
) : WarpTargetSocketConnector {
    override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
        require(!target.isUnresolved && target.port == WSS_PORT) {
            "WARP TGWSS requires a resolved numeric Telegram IPv4 endpoint on TCP/443"
        }
        val remote = target.address as? Inet4Address
            ?: throw IOException("WARP TGWSS does not accept IPv6 endpoints")
        require(TelegramDestination.resolve(remote.hostAddress, target.port) != null) {
            "WARP TGWSS destination is outside the Telegram endpoint allowlist"
        }
        val networkInterface = findWarpInterface()
        val local = networkInterface.inetAddresses.asSequence()
            .filterIsInstance<Inet4Address>()
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isMulticastAddress }
            .singleOrNull()
            ?: throw IOException("WARP adapter must expose exactly one usable IPv4 address")
        WindowsRouteConfigurator().verifyWarpTelegramRoute(warpInterfaceName, remote.hostAddress)

        val socket = Socket()
        var flowLease: AutoCloseable? = null
        try {
            socket.bind(InetSocketAddress(local, 0))
            flowLease = WindowsEgressGuard.permitWarpTelegramFlow(
                WindowsEgressGuard.WarpTelegramFlow(
                    interfaceIndex = networkInterface.index,
                    localAddress = socket.localAddress.hostAddress,
                    localPort = socket.localPort,
                    remoteAddress = remote.hostAddress,
                ),
            )
            socket.connect(InetSocketAddress(remote, target.port), timeoutMillis.coerceIn(1, MAX_CONNECT_TIMEOUT_MILLIS))
            if (socket.localAddress != local || socket.inetAddress != remote || socket.port != target.port) {
                throw IOException("WARP TGWSS socket tuple changed after its WFP lease was installed")
            }
            WindowsRouteConfigurator().verifyWarpTelegramRoute(warpInterfaceName, remote.hostAddress)
            return WarpTargetSocketConnection(target, socket, flowLease).also { flowLease = null }
        } catch (failure: Throwable) {
            runCatching { socket.close() }.onFailure(failure::addSuppressed)
            runCatching { flowLease?.close() }.onFailure(failure::addSuppressed)
            if (failure is IOException) throw failure
            throw IOException("Could not connect through the exact WARP Telegram route", failure)
        }
    }

    private fun findWarpInterface(): NetworkInterface {
        val matches = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.name == warpInterfaceName || it.displayName == warpInterfaceName }
        val networkInterface = matches.singleOrNull()
            ?: throw IOException("The selected WARP adapter is unavailable")
        if (!networkInterface.isUp || networkInterface.index <= 0 ||
            networkInterface.name == ru.ozero.desktop.vpn.routing.RoutePlan.SINGBOX_WINDOWS_INTERFACE
        ) {
            throw IOException("The selected WARP adapter is not ready")
        }
        return networkInterface
    }

    private companion object {
        const val WSS_PORT = 443
        const val MAX_CONNECT_TIMEOUT_MILLIS = 15_000
    }
}
