package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsAmneziaWarpSessionProviderTest {
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `egress-only session leaves route ownership with the policy supervisor`() {
        val plan = RoutePlan(
            interfaceName = "ozero123456789",
            tunnelRoutes = emptyList(),
            bypassRoutes = listOf("198.51.100.1/32"),
            fwmark = null,
            egressOnly = true,
        )

        assertFalse(shouldActivateWindowsWarpRouteLease(plan))
    }

    @Test
    fun `routing is delegated to the guarded Windows route lease`() {
        val config = """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
        """.trimIndent()

        val updated = provider.withRoutingTableDisabled(config)

        assertTrue(updated.contains("Table = off"))
        assertTrue(updated.indexOf("Table = off") < updated.indexOf("[Peer]"))
        assertTrue(updated.contains("AllowedIPs = 0.0.0.0/0"))
    }

    @Test
    fun `routing override and malformed section layout are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Interface]\nTable = auto\n[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.withRoutingTableDisabled("[Peer]\nAllowedIPs = 0.0.0.0/0")
        }
    }
}
