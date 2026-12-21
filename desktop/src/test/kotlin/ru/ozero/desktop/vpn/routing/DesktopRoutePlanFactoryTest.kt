package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
    fun `Linux bypass LAN plan uses public route partitions and explicit endpoint bypasses`() {
        withOsName("Linux") {
            val plan = DesktopRoutePlanFactory.create(
                tunnelConfig = HevSocksTunnelConfig(),
                upstreamHosts = listOf("1.1.1.1", "2001:4860:4860::8888"),
                bypassLan = true,
            )

            assertTrue(plan.bypassLan)
            assertEquals(RoutePlan.MARKED_PROXY_FWMARK, plan.fwmark)
            assertTrue(plan.tunnelRoutes.contains("1.0.0.0/8"))
            assertTrue(plan.tunnelRoutes.contains("2000::/3"))
            assertFalse(plan.tunnelRoutes.contains("10.0.0.0/8"))
            assertEquals(setOf("1.1.1.1/32", "2001:4860:4860::8888/128"), plan.bypassRoutes.toSet())
            assertFalse(plan.bypassRoutes.contains("10.0.0.0/8"))
        }
    }

    @Test
    fun `disabling IPv6 in LAN bypass omits tunnel IPv6 and preserves endpoint bypasses`() {
        withOsName("Linux") {
            val plan = DesktopRoutePlanFactory.create(
                tunnelConfig = HevSocksTunnelConfig(),
                upstreamHosts = listOf("1.1.1.1"),
                bypassLan = true,
                ipv6Enabled = false,
            )

            assertTrue(plan.bypassLan)
            assertEquals(listOf("198.18.0.1/32"), plan.addresses)
            assertFalse(plan.tunnelRoutes.any { ':' in it })
            assertEquals(listOf("1.1.1.1/32"), plan.bypassRoutes)
            assertFalse(plan.bypassRoutes.any { ':' in it })
        }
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
    fun `disabled IPv6 rejects an IPv6 only upstream instead of installing a physical bypass`() {
        assertThrows(RouteConfigurationException::class.java) {
            DesktopRoutePlanFactory.create(
                tunnelConfig = HevSocksTunnelConfig(),
                upstreamHosts = listOf("2001:db8::13"),
                ipv6Enabled = false,
            )
        }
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

    @Test
    fun `Windows route plan uses an unmarked full tunnel and preserves every upstream host route`() {
        withOsName("Windows 11") {
            val plan = DesktopRoutePlanFactory.create(
                tunnelConfig = HevSocksTunnelConfig(),
                upstreamHosts = listOf("1.1.1.1", "2606:4700:4700::1111"),
            )

            assertNull(plan.fwmark)
            assertEquals(
                listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
                plan.tunnelRoutes,
            )
            assertEquals(setOf("1.1.1.1/32", "2606:4700:4700::1111/128"), plan.bypassRoutes.toSet())
        }
    }

    @Test
    fun `route plan rejects unsupported operating systems before resolving upstreams`() {
        withOsName("FreeBSD") {
            val failure = assertThrows(RouteConfigurationException::class.java) {
                DesktopRoutePlanFactory.create(
                    tunnelConfig = HevSocksTunnelConfig(),
                    upstreamHosts = emptyList(),
                )
            }

            assertEquals("Routing is not supported on this operating system", failure.message)
        }
    }

    @Test
    fun `Windows plans require explicit upstream endpoints for protected bypass routes`() {
        withOsName("Windows 11") {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopRoutePlanFactory.create(
                    tunnelConfig = HevSocksTunnelConfig(),
                    upstreamHosts = emptyList(),
                )
            }
        }
    }

    private fun withOsName(osName: String, action: () -> Unit) {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", osName)
            action()
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }
}
