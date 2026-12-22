package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpTunnelServiceBackendValidationTest {
    @Test
    fun `service requires a previously resolved numeric WARP peer`() {
        val unresolved = profile.replace("162.159.192.1:2408", "example.org:2408")
        assertThrows(IllegalArgumentException::class.java) {
            WindowsWarpTunnelServiceBackend().validateAndBuildPlan(unresolved, "ozero123456789", false, false)
        }
    }

    @Test
    fun `install checks byte budget before parsing and rejects an invalid identity before runtime setup`() {
        val backend = WindowsWarpTunnelServiceBackend()
        val atLimit = "Я".repeat(30 * 1024)
        val tooLarge = assertThrows(IllegalArgumentException::class.java) {
            backend.install(atLimit + "x", "ozero123456789")
        }
        assertEquals("WARP profile exceeds service limits", tooLarge.message)
        val invalidProfile = assertThrows(IllegalArgumentException::class.java) {
            backend.install(atLimit, "ozero123456789")
        }
        assertEquals("The WARP profile is invalid", invalidProfile.message)
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            assertThrows(IllegalArgumentException::class.java) { backend.install(profile, "invalid") }
        } else {
            val rejected = assertThrows(IllegalStateException::class.java) { backend.install(profile, "invalid") }
            assertTrue(rejected.message.orEmpty().contains("only on Windows"))
        }
    }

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
            Endpoint = 162.159.192.1:2408
        """.trimIndent()
    }
}
