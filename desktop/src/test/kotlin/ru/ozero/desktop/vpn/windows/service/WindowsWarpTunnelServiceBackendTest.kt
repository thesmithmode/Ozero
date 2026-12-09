package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.enginewarp.WarpIniBuilder

class WindowsWarpTunnelServiceBackendTest {
    @Test
    fun `generated installed smoke profile passes service egress validation`() {
        val parsed = DesktopWarpProfile.parse(generatedIpv4OnlyProfile)
        val profile = (parsed as DesktopWarpProfileResult.Parsed).profile
        val resolved = DesktopWarpRoutePlanFactory.create(
            config = profile.config.copy(peerEndpoint = "198.51.100.1:2408"),
            linux = false,
            egressOnly = true,
        )
        val backend = WindowsWarpTunnelServiceBackend()

        val plan = backend.validateAndBuildPlan(
            configIni = WarpIniBuilder.build(resolved.config),
            tunnelName = "ozero123456789",
            bypassLan = false,
            egressOnly = true,
        )

        assertEquals("ozero123456789", plan.interfaceName)
        assertEquals(true, plan.egressOnly)
        assertEquals(false, plan.bypassLan)
        assertEquals(null, plan.fwmark)
        assertEquals(listOf("10.64.0.2/32"), plan.addresses)
    }

    private companion object {
        const val generatedIpv4OnlyProfile = """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0
            Endpoint = engage.cloudflareclient.com:2408
        """.trimIndent()
    }
}
