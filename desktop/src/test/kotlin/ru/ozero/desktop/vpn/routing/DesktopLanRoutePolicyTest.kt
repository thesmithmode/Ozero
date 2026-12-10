package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.net.InetAddress

class DesktopLanRoutePolicyTest {
    @Test
    fun `IPv6 lan bypass routes public unicast through tunnel and keeps reserved blocks outside`() {
        val tunnel = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = true)
        val bypass = DesktopLanRoutePolicy.bypassRoutes(includeIpv6 = true)

        assertTrue(tunnel.contains("2000::/3"))
        assertEquals(listOf("::/3", "4000::/2", "8000::/1"), bypass.takeLast(3))
        assertFalse(bypass.any { it == "2000::/3" })
        assertFalse(tunnel.any { it in listOf("::/3", "4000::/2", "8000::/1") })
    }

    @Test
    fun `IPv4-only lan bypass retains local IPv6 bypass and excludes public IPv6 routes`() {
        assertTrue(DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = false).none { ':' in it })
        val bypass = DesktopLanRoutePolicy.bypassRoutes(includeIpv6 = false)
        assertEquals(listOf("fc00::/7", "fe80::/10"), bypass.takeLast(2))
        assertFalse(bypass.any { it in listOf("::/3", "4000::/2", "8000::/1") })
    }

    @Test
    fun `public address routes and bypass ranges are disjoint and cover IPv4`() {
        val tunnel = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = false).map(RouteInputs::network)
        val bypass = DesktopLanRoutePolicy.bypassRoutes(includeIpv6 = false).map(RouteInputs::network)

        assertTrue(tunnel.size < RoutePlan.MAX_PLAN_ENTRIES)
        assertTrue(bypass.size < RoutePlan.MAX_PLAN_ENTRIES)
        assertTrue(tunnel.none { t -> bypass.any { b -> overlaps(t.prefix, b.prefix) } })
        assertTrue(bypass.any { it.prefix == "10.0.0.0/8" })
        assertTrue(bypass.any { it.prefix == "192.168.0.0/16" })
        assertTrue(tunnel.any { it.prefix == "1.0.0.0/8" })
        assertFalse(tunnel.any { it.prefix == "192.168.0.0/16" })
    }

    @Test
    fun `lan mode keeps route family partial so Windows guard blocks public fallback only`() {
        val routes = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = true)
        val plan = RoutePlan(
            interfaceName = "ozero123456789",
            tunnelRoutes = routes,
            bypassRoutes = listOf("198.51.100.2/32"),
            bypassLan = true,
            fwmark = null,
        )

        assertFalse(WindowsRouteSafety.isFullTunnel(plan))
        assertTrue(plan.bypassLan)
    }

    private fun overlaps(left: String, right: String): Boolean {
        val a = RouteInputs.network(left)
        val b = RouteInputs.network(right)
        if (a.address.family != b.address.family) return false
        fun interval(network: IpNetwork): Pair<BigInteger, BigInteger> {
            val address = BigInteger(1, InetAddress.getByName(network.prefix.substringBeforeLast('/')).address)
            val prefix = network.prefix.substringAfterLast('/').toInt()
            val end = address.add(BigInteger.ONE.shiftLeft(network.address.prefixBits - prefix))
            return address to end
        }
        val (aStart, aEnd) = interval(a)
        val (bStart, bEnd) = interval(b)
        return aStart < bEnd && bStart < aEnd
    }
}
