package ru.ozero.desktop

import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpIniBuilder

/** Acceptance-build-only route lease for one fixed, non-routable synthetic profile. */
internal object WindowsWarpRollbackSmokePlan {
    const val TUNNEL_ROUTE = "192.0.2.77/32"
    const val PEER_ROUTE = "198.51.100.1/32"
    private val binding: String? by lazy { WindowsWarpSmokeIdentity.packageBinding() }
    val profile: String by lazy { profile(WindowsWarpSmokeIdentity.client(binding)) }

    private fun profile(identity: WindowsWarpSmokeIdentity): String = """
        [Interface]
        PrivateKey = ${identity.privateKey}
        Address = 192.0.2.9/32
        DNS = 192.0.2.53

        [Peer]
        PublicKey = ${identity.peerPublicKey}
        AllowedIPs = $TUNNEL_ROUTE
        Endpoint = 198.51.100.1:2408
    """.trimIndent()

    private val clientConfig: WarpConfig by lazy { canonical(profile) }

    private fun canonical(ini: String): WarpConfig {
        val parsed = WarpConfParser.parse(ini).getOrThrow()
        return WarpConfParser.parse(WarpIniBuilder.build(parsed)).getOrThrow()
    }

    fun build(config: WarpConfig, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean): RoutePlan? =
        exactPlan(config, tunnelName, bypassLan, egressOnly, clientConfig)

    // The service accepts only an identity committed in its own verified package, never a client path or environment.
    fun buildBound(config: WarpConfig, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean): RoutePlan? =
        boundPlan(config, tunnelName, bypassLan, egressOnly, binding)

    internal fun boundPlan(
        config: WarpConfig, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean, packageBinding: String?,
    ): RoutePlan? {
        if (packageBinding == null) return null
        val identity = WindowsWarpSmokeIdentity(config.privateKey, config.peerPublicKey)
        if (identity.commitment() != packageBinding) return null
        return exactPlan(config, tunnelName, bypassLan, egressOnly, canonical(profile(identity)))
    }

    private fun exactPlan(
        config: WarpConfig, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean, expectedConfig: WarpConfig,
    ): RoutePlan? {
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
