package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig

class DesktopRoutePlanFactoryTest {
    @Test
    fun `default proxy route plan carries both address families through HEV`() {
        val config = HevSocksTunnelConfig()
        val plan = DesktopRoutePlanFactory.create(
            tunnelConfig = config,
            upstreamHosts = listOf("1.1.1.1", "2606:4700:4700::1111"),
        )

        assertEquals("fc00::1", config.ipv6Address)
        assertEquals(listOf("198.18.0.1/32", "fc00::1/128"), plan.addresses)
        assertTrue(plan.tunnelRoutes.containsAll(listOf("::/1", "8000::/1")))
        assertTrue(plan.bypassRoutes.contains("2606:4700:4700::1111/128"))
    }

    @Test
    fun `explicit IPv4-only HEV configuration does not install IPv6 routes`() {
        val plan = DesktopRoutePlanFactory.create(
            tunnelConfig = HevSocksTunnelConfig(ipv6Address = null),
            upstreamHosts = listOf("1.1.1.1"),
        )

        assertEquals(listOf("198.18.0.1/32"), plan.addresses)
        assertFalse(plan.tunnelRoutes.any { it.contains(':') })
        assertFalse(plan.bypassRoutes.any { it.contains(':') })
    }

    @Test
    fun `disabling IPv6 omits IPv6 HEV address and system routes`() {
        val plan = DesktopRoutePlanFactory.create(
            tunnelConfig = HevSocksTunnelConfig(),
            upstreamHosts = listOf("1.1.1.1"),
            ipv6Enabled = false,
        )

        assertEquals(listOf("198.18.0.1/32"), plan.addresses)
        assertFalse(plan.tunnelRoutes.any { it.contains(':') })
    }

    @Test
    fun `standalone Linux ByeDPI routes user traffic through HEV and leaves marked engine sockets on main`() {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Linux")
            val plan = DesktopRoutePlanFactory.create(
                tunnelConfig = HevSocksTunnelConfig(),
                upstreamHosts = emptyList(),
            )

            assertEquals(
                listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
                plan.tunnelRoutes,
            )
            assertTrue(plan.bypassRoutes.isEmpty())
            assertEquals(RoutePlan.MARKED_PROXY_FWMARK, plan.fwmark)
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }
}
