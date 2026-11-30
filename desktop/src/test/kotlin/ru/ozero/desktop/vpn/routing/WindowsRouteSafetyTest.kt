package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteSafetyTest {
    @Test
    fun `full tunnel is recognized across both IPv4 halves`() {
        assertTrue(isFullTunnel("0.0.0.0/1", "128.0.0.0/1"))
    }

    @Test
    fun `full tunnel is recognized across both IPv6 halves`() {
        assertTrue(isFullTunnel("::/1", "8000::/1"))
    }

    @Test
    fun `partial or incomplete tunnel routes do not claim full tunnel`() {
        assertFalse(isFullTunnel("10.0.0.0/8"))
        assertFalse(isFullTunnel("0.0.0.0/1"))
        assertFalse(isFullTunnel("::/1"))
    }

    private fun isFullTunnel(vararg routes: String): Boolean = WindowsRouteSafety.isFullTunnel(
        RoutePlan(
            interfaceName = "ozero123456789",
            tunnelRoutes = routes.toList(),
            bypassRoutes = listOf("198.51.100.2/32"),
            fwmark = null,
        ),
    )
}
