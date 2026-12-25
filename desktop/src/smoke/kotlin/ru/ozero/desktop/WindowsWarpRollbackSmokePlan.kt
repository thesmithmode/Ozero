package ru.ozero.desktop

import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpIniBuilder

/** Acceptance-build-only route lease for one fixed, non-routable synthetic profile. */
internal object WindowsWarpRollbackSmokePlan {
    const val TUNNEL_ROUTE = "192.0.2.77/32"
    const val PEER_ROUTE = "198.51.100.1/32"
    val profile = """
        [Interface]
        PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        Address = 192.0.2.9/32
        DNS = 192.0.2.53

        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        AllowedIPs = $TUNNEL_ROUTE
        Endpoint = 198.51.100.1:2408
    """.trimIndent()

    private val expectedConfig: WarpConfig by lazy {
        val parsed = WarpConfParser.parse(profile).getOrThrow()
        WarpConfParser.parse(WarpIniBuilder.build(parsed)).getOrThrow()
    }

    fun build(config: WarpConfig, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean): RoutePlan? {
        if (bypassLan || egressOnly || config != expectedConfig) return null
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "Invalid service-owned WARP tunnel identity"
        }
        return RoutePlan(
            interfaceName = tunnelName,
            addresses = listOf("192.0.2.9/32"),
            mtu = expectedConfig.mtu,
            fwmark = null,
            tunnelRoutes = listOf(TUNNEL_ROUTE),
            bypassRoutes = listOf(PEER_ROUTE),
        )
    }
}
