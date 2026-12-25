package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.installedWindowsWarpSmokePlan
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsAmneziaWarpSessionProvider
import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpIniBuilder

/** LocalSystem-only WARP adapter. The client supplies profile data, never an executable, path, or command. */
internal class WindowsWarpTunnelServiceBackend(
    private val provider: WindowsAmneziaWarpSessionProvider = WindowsAmneziaWarpSessionProvider(),
    private val handshake: WindowsWarpHandshake = WindowsWarpHandshake(),
    private val smokePlan: (ru.ozero.enginewarp.WarpConfig, String, Boolean, Boolean) -> RoutePlan? =
        ::installedWindowsWarpSmokePlan,
) : WindowsWarpTunnelBackend {
    override fun validateAndBuildPlan(
        configIni: String,
        tunnelName: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
    ): RoutePlan {
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "Invalid service-owned WARP tunnel identity"
        }
        require(configIni.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES) {
            "WARP profile exceeds service limits"
        }
        val config = WarpConfParser.parse(configIni).getOrNull()
            ?: throw IllegalArgumentException("The WARP profile is invalid")
        // The unprivileged client resolves the peer with its IPv6 policy before sending the profile.
        // Never repeat hostname DNS in the privileged service, where that policy is unavailable.
        RouteInputs.ip(DesktopWarpRoutePlanFactory.parseEndpoint(config.peerEndpoint).first)
        smokePlan(config, tunnelName, bypassLan, egressOnly)?.let { return it }
        return DesktopWarpRoutePlanFactory.create(
            config = config,
            linux = false,
            bypassLan = bypassLan,
            egressOnly = egressOnly,
            interfaceName = tunnelName,
        ).routePlan
    }

    override fun install(configIni: String, tunnelName: String): AutoCloseable {
        require(configIni.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES) {
            "WARP profile exceeds service limits"
        }
        val config = WarpConfParser.parse(configIni).getOrNull()
            ?: throw IllegalArgumentException("The WARP profile is invalid")
        return provider.installServiceTunnel(WarpIniBuilder.build(config), tunnelName)
    }

    override fun awaitHandshake(tunnelName: String, installedAt: Long): Boolean =
        handshake.await(tunnelName, installedAt)

    override fun recover(tunnelName: String) = provider.recoverServiceTunnel(tunnelName)

    private companion object {
        const val MAX_CONFIG_BYTES = 60 * 1024
    }
}
