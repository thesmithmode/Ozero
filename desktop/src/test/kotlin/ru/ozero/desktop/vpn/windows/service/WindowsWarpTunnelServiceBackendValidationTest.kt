package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpTunnelServiceBackendValidationTest {
    @Test
    fun `WARP plan validation rejects bad tunnel identity invalid profile and oversized UTF8 profile`() {
        val backend = WindowsWarpTunnelServiceBackend()

        val identityFailure = assertThrows(IllegalArgumentException::class.java) {
            backend.validateAndBuildPlan(profile, "ozero-short", bypassLan = false, egressOnly = true)
        }
        assertTrue(identityFailure.message.orEmpty().contains("tunnel identity"))

        val profileFailure = assertThrows(IllegalArgumentException::class.java) {
            backend.validateAndBuildPlan("not a wireguard profile", "ozero123456789", false, true)
        }
        assertEquals("The WARP profile is invalid", profileFailure.message)

        val largeProfile = "x".repeat(60 * 1024 + 1)
        val sizeFailure = assertThrows(IllegalArgumentException::class.java) {
            backend.validateAndBuildPlan(largeProfile, "ozero123456789", false, true)
        }
        assertTrue(sizeFailure.message.orEmpty().contains("exceeds service limits"))
    }

    @Test
    fun `valid WARP profile reflects LAN and full tunnel policy switches`() {
        val plan = WindowsWarpTunnelServiceBackend().validateAndBuildPlan(
            configIni = profile,
            tunnelName = "ozero123456789",
            bypassLan = true,
            egressOnly = false,
        )

        assertEquals("ozero123456789", plan.interfaceName)
        assertEquals(true, plan.bypassLan)
        assertEquals(false, plan.egressOnly)
        assertEquals(null, plan.fwmark)
    }

    private companion object {
        val profile = """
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
