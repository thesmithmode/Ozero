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

    @Test
    fun `standalone service rejects incomplete routes and mismatched address families before install`() {
        val backend = WindowsWarpTunnelServiceBackend()
        val dual = profile.replace("10.64.0.2/32", "10.64.0.2/32, fd00::2/128")
        val invalid = listOf(
            profile.replace("0.0.0.0/0", "10.123.0.0/16"),
            profile.replace("0.0.0.0/0", "0.0.0.0/1"),
            profile.replace("0.0.0.0/0", "::/0"),
            profile.replace("10.64.0.2/32", "fd00::2/128"),
            profile.replace("10.64.0.2/32", "0.0.0.0/32"),
            profile.replace("0.0.0.0/0", "0.0.0.0/0, ::/0"),
            dual.replace("0.0.0.0/0", "10.0.0.0/8, ::/0"),
            dual.replace("0.0.0.0/0", "0.0.0.0/0, ::/1"),
        )
        for (ini in invalid) {
            for (bypass in listOf(false, true)) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    backend.validateAndBuildPlan(ini, "ozero123456789", bypass, egressOnly = false)
                }
                assertTrue(failure.message.orEmpty().contains("AllowedIPs"))
            }
        }
    }

    @Test
    fun `complete split routes are accepted for dual stack and converted only for LAN bypass`() {
        val backend = WindowsWarpTunnelServiceBackend()
        val routes = listOf("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/1", "::/1", "8000::/1")
        val dual = profile.replace("10.64.0.2/32", "10.64.0.2/32, fd00::2/128")
            .replace("0.0.0.0/0", routes.joinToString(", "))
        val full = backend.validateAndBuildPlan(dual, "ozero123456789", false, false)
        assertEquals(routes, full.tunnelRoutes)
        val bypass = backend.validateAndBuildPlan(dual, "ozero123456789", true, false)
        assertTrue("2000::/3" in bypass.tunnelRoutes)
        assertTrue("0.0.0.0/2" !in bypass.tunnelRoutes)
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
