package ru.ozero.desktop.vpn.routing

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutePlanValidationBoundaryTest {
    private val plan = RoutePlan("ozero", tunnelRoutes = listOf("0.0.0.0/0"), bypassRoutes = listOf("192.0.2.1/32"))

    @Test
    fun `literal interface and address fields reject whitespace NUL and overflowing octets`() {
        for (invalid in listOf("", " ", " ozero", "ozero ", "oz\u0000ero")) {
            assertThrows(IllegalArgumentException::class.java) { plan.copy(interfaceName = invalid) }
        }
        for (invalid in listOf("", " ", " 192.0.2.2/32", "192.0.2.2/32 ", "192.0.2.2/3\u00002")) {
            assertThrows(IllegalArgumentException::class.java) { RouteInputs.addressPrefix(invalid) }
            assertThrows(IllegalArgumentException::class.java) { RouteInputs.network(invalid) }
        }
        for (invalid in listOf("192.0.2.2147483648", "192.0.2.\u00001", " 192.0.2.1")) {
            assertThrows(IllegalArgumentException::class.java) { RouteInputs.ip(invalid) }
        }
    }

    @Test
    fun `bounded metadata cannot substitute an equally sized LAN route set or broad Telegram network`() {
        val public = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = false)
        val substituted = public.dropLast(1) + public.first()
        assertThrows(IllegalArgumentException::class.java) { plan.copy(tunnelRoutes = substituted, bypassLan = true) }
        assertThrows(IllegalArgumentException::class.java) {
            plan.copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozero", "149.154.175.0/24")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan.copy(warpTelegramRoutes = List(65) { WarpTelegramRoute("ozero", "149.154.175.$it/32") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan.copy(tunnelRoutes = List(RoutePlan.MAX_PLAN_ENTRIES + 1) { "192.0.2.0/24" })
        }
        for (mtu in listOf(RoutePlan.MIN_MTU - 1, RoutePlan.MAX_MTU + 1)) {
            assertThrows(IllegalArgumentException::class.java) { plan.copy(mtu = mtu) }
        }
    }

    @Test
    fun `scoped DNS answers cannot enter permanent host routes even with a valid numeric address`() {
        val scoped = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1").address, 2)
        val resolver = UpstreamBypassResolver(lookup = { arrayOf(scoped) })
        val error = assertThrows(RouteConfigurationException::class.java) {
            resolver.resolveWithTimeout(listOf("test-host.example"), 5_000)
        }
        assertTrue(error.cause is IllegalArgumentException)
        assertEquals("DNS returned a non-numeric upstream address", error.message)
        assertEquals(
            listOf("192.0.2.1/32"),
            resolver.resolve(listOf("192.0.2.1"), listOf("test-host.example")),
        )
        assertThrows(IllegalArgumentException::class.java) { resolver.resolveWithTimeout(listOf("192.0.2.1"), 0) }
    }

    @Test
    fun `invalid selector bounds and overflowing schema numbers are rejected before policy activation`() {
        for (value in listOf("-2147483649", "2147483648", "1.25", "1e400", "0")) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutingPolicyJson.fromJson("""{"defaultAction":"ENGINE","version":$value,"rules":[]}""")
            }
        }
        val suffix = DesktopRoutingRule(
            id = "suffix",
            priority = 1,
            enabled = true,
            action = DesktopRoutingAction.BLOCK,
            domainSuffixes = listOf("test-host.example"),
        )
        assertEquals(listOf("test-host.example"), suffix.domainSuffixes)
        for (name in listOf(" leading", "trailing ", "a".repeat(2049))) {
            assertThrows(IllegalArgumentException::class.java) { suffix.copy(processNames = listOf(name)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            suffix.copy(processPaths = listOf("/" + "a".repeat(2048)))
        }
    }
}
