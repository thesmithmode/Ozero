package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteSafetyTest {
    @Test
    fun `IPv6 route addresses stay compressed and canonical`() {
        assertEquals("::/0", RouteInputs.network("::/0").prefix)
        assertEquals("2001:db8::/32", RouteInputs.network("2001:db8::/32").prefix)
        assertEquals("2001:db8::1", RouteInputs.ip("2001:db8::1").literal)
    }

    @Test
    fun `full tunnel is recognized across both IPv4 halves`() {
        assertTrue(isFullTunnel("0.0.0.0/1", "128.0.0.0/1"))
    }

    @Test
    fun `full tunnel is recognized across both IPv6 halves`() {
        assertTrue(isFullTunnel("::/1", "8000::/1"))
    }

    @Test
    fun `overlapping out of order route intervals still prove complete family coverage`() {
        assertTrue(
            isFullTunnel(
                "128.0.0.0/1",
                "64.0.0.0/2",
                "32.0.0.0/3",
                "0.0.0.0/2",
            ),
        )
        assertTrue(isFullTunnel("c000::/2", "4000::/2", "8000::/1", "::/2", "6000::/3"))
    }

    @Test
    fun `small uncovered interval prevents full tunnel classification`() {
        assertFalse(isFullTunnel("0.0.0.0/2", "64.0.0.0/3", "128.0.0.0/1"))
        assertFalse(isFullTunnel("::/2", "4000::/3", "8000::/1"))
    }

    @Test
    fun `partial or incomplete tunnel routes do not claim full tunnel`() {
        assertFalse(isFullTunnel("10.0.0.0/8"))
        assertFalse(isFullTunnel("0.0.0.0/1"))
        assertFalse(isFullTunnel("::/1"))
    }

    @Test
    fun `one complete address family keeps the egress guard active when the other family is partial`() {
        val ipv4Complete = routePlan(
            "0.0.0.0/1", "128.0.0.0/1", "2001:db8::/32",
        )
        val ipv6Complete = routePlan(
            "10.0.0.0/8", "::/1", "8000::/1",
        )

        assertTrue(WindowsRouteSafety.isFullIPv4Tunnel(ipv4Complete))
        assertTrue(WindowsRouteSafety.isFullTunnel(ipv4Complete))
        assertFalse(WindowsRouteSafety.isFullIPv4Tunnel(ipv6Complete))
        assertTrue(WindowsRouteSafety.isFullTunnel(ipv6Complete))
    }

    @Test
    fun `complementary routes across families do not combine into a full tunnel`() {
        val plan = routePlan("0.0.0.0/1", "8000::/1")

        assertFalse(WindowsRouteSafety.isFullIPv4Tunnel(plan))
        assertFalse(WindowsRouteSafety.isFullTunnel(plan))
    }

    @Test
    fun `egress-only WARP plan has no system routes`() {
        val plan = RoutePlan(
            interfaceName = "ozero123456789",
            tunnelRoutes = emptyList(),
            bypassRoutes = listOf("198.51.100.2/32"),
            fwmark = null,
            egressOnly = true,
        )

        assertTrue(plan.tunnelRoutes.isEmpty())
        assertFalse(WindowsRouteSafety.isFullTunnel(plan))
    }

    @Test
    fun `WARP scoped endpoint route accepts only allowlisted IPv4 host routes`() {
        val route = WarpTelegramRoute("ozero123456789", "149.154.175.50/32")
        val plan = RoutePlan(
            interfaceName = "ozero123456789",
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
            bypassRoutes = listOf("198.51.100.2/32"),
            fwmark = null,
            warpTelegramRoutes = listOf(route),
            bridgeRouteTables = emptyList(),
        )

        assertEquals(listOf(route), plan.warpTelegramRoutes)
        val pinnedDnsRoute = WarpTelegramRoute("ozero123456789", "1.1.1.1/32")
        assertEquals(
            listOf(route, pinnedDnsRoute),
            plan.copy(warpTelegramRoutes = listOf(route, pinnedDnsRoute)).warpTelegramRoutes,
        )
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = "ozero123456789",
                tunnelRoutes = plan.tunnelRoutes,
                bypassRoutes = plan.bypassRoutes,
                fwmark = null,
                warpTelegramRoutes = listOf(WarpTelegramRoute("ozero123456789", "149.154.175.50/24")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = "ozero123456789",
                tunnelRoutes = plan.tunnelRoutes,
                bypassRoutes = plan.bypassRoutes,
                fwmark = null,
                warpTelegramRoutes = listOf(WarpTelegramRoute("ozero123456789", "1.0.0.1/32")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = "ozero123456789",
                tunnelRoutes = plan.tunnelRoutes,
                bypassRoutes = plan.bypassRoutes,
                fwmark = null,
                warpTelegramRoutes = listOf(WarpTelegramRoute("ozero123456789", "2606:4700::/128")),
            )
        }
    }

    @Test
    fun `WARP Telegram route rejects duplicate destination ownership`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = "ozero123456789",
                tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
                bypassRoutes = listOf("198.51.100.2/32"),
                fwmark = null,
                warpTelegramRoutes = listOf(
                    WarpTelegramRoute("ozero123456789", "149.154.175.50/32"),
                    WarpTelegramRoute("ozero123456789", "149.154.175.50/32"),
                ),
            )
        }
    }

    @Test
    fun `WARP Telegram route may target a different reserved adapter from the policy tunnel`() {
        val route = WarpTelegramRoute("ozeroW12345678", "149.154.175.50/32")
        val plan = RoutePlan(
            interfaceName = "ozero123456789",
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.2/32"),
            fwmark = null,
            warpTelegramRoutes = listOf(route),
        )

        assertEquals(listOf(route), plan.warpTelegramRoutes)
    }

    @Test
    fun `WARP Telegram route rejects an untrusted target adapter alias`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = "ozero123456789",
                tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
                bypassRoutes = listOf("198.51.100.2/32"),
                fwmark = null,
                warpTelegramRoutes = listOf(WarpTelegramRoute("Ethernet", "149.154.175.50/32")),
            )
        }
    }

    @Test
    fun `WARP Telegram routes cannot split one lease across multiple target adapters`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = "ozero123456789",
                tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
                bypassRoutes = listOf("198.51.100.2/32"),
                fwmark = null,
                warpTelegramRoutes = listOf(
                    WarpTelegramRoute("ozeroW12345678", "149.154.175.50/32"),
                    WarpTelegramRoute("ozeroW87654321", "149.154.175.51/32"),
                ),
            )
        }
    }

    @Test
    fun `Windows FPTN route plan accepts only numeric negotiated DNS`() {
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
            bypassRoutes = listOf("198.51.100.2/32"),
            fwmark = null,
        )

        assertTrue(plan.dnsServers.isNotEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            RoutePlan(
                interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                dnsServers = listOf("resolver.example"),
                tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
                bypassRoutes = listOf("198.51.100.2/32"),
                fwmark = null,
            )
        }
    }

    @Test
    fun `bridge egress accepts one live non-hardware Ozero adapter`() {
        assertEquals(
            7,
            WindowsBridgeAdapterResolver.interfaceIndexForEgress(
                "ozero-fptn",
                "BRIDGE|7|ozero-fptn|Up|False",
            ),
        )
    }

    @Test
    fun `bridge egress rejects hardware adapters and unavailable identities`() {
        listOf(
            "ozero-fptn" to "BRIDGE|7|ozero-fptn|Up|True",
            "ozero-fptn" to "BRIDGE|7|ozero-fptn|Down|False",
            "ozero-fptn" to "BRIDGE|0|ozero-fptn|Up|False",
            "ozero-fptn" to "BRIDGE|invalid|ozero-fptn|Up|False",
            "ozero-fptn" to "BRIDGE|7|ozero-urnet|Up|False",
            "ozero-fptn" to "BRIDGE|7|ozero-fptn|Up|Unknown",
            "ozero-fptn" to "BRIDGE|7",
            "ozero-fptn" to "",
            "ozero-fptn" to "BRIDGE|7|ozero-fptn|Up|False\nBRIDGE|8|ozero-fptn|Up|False",
            "not-reserved" to "BRIDGE|7|not-reserved|Up|False",
        ).forEach { (interfaceName, record) ->
            assertThrows(RouteConfigurationException::class.java) {
                WindowsBridgeAdapterResolver.interfaceIndexForEgress(interfaceName, record)
            }
        }
    }

    private fun isFullTunnel(vararg routes: String): Boolean = WindowsRouteSafety.isFullTunnel(
        routePlan(*routes),
    )

    private fun routePlan(vararg routes: String): RoutePlan = RoutePlan(
        interfaceName = "ozero123456789",
        tunnelRoutes = routes.toList(),
        bypassRoutes = listOf("198.51.100.2/32"),
        fwmark = null,
    )
}
