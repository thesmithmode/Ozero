package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RouteInputsCanonicalizationMatrixTest {
    @Test
    fun `canonicalizes IPv4 and IPv6 routes at prefix boundaries`() {
        assertEquals("0.0.0.0/0", RouteInputs.network("192.0.2.255/0").prefix)
        assertEquals("192.0.2.0/24", RouteInputs.network("192.0.2.255/24").prefix)
        assertEquals("192.0.2.255/32", RouteInputs.network("192.0.2.255/32").prefix)
        assertEquals("::/0", RouteInputs.network("2001:db8::7/0").prefix)
        assertEquals("2001:db8::/64", RouteInputs.network("2001:db8::ffff/64").prefix)
        assertEquals("2001:db8::7/128", RouteInputs.network("2001:db8::7/128").prefix)
        assertEquals("2001:db8::7/64", RouteInputs.addressPrefix("2001:0db8:0:0:0:0:0:7/64").prefix)
    }

    @Test
    fun `IPv6 canonicalizer chooses the longest earliest run and leaves short zero runs intact`() {
        assertEquals("2001::1:0:0:1:1", RouteInputs.ip("2001:0:0:1:0:0:1:1").literal)
        assertEquals("2001:db8:1::", RouteInputs.ip("2001:db8:1:0:0:0:0:0").literal)
        assertEquals("::1:2:3:4", RouteInputs.ip("0:0:0:0:1:2:3:4").literal)
        assertEquals("2001:db8:0:1:2:3:4:5", RouteInputs.ip("2001:db8:0:1:2:3:4:5").literal)
        assertEquals("2001:db8:1:2:3:4:5:6", RouteInputs.ip("2001:db8:1:2:3:4:5:6").literal)
    }

    @Test
    fun `rejects invalid numeric address syntax without resolving hostnames`() {
        listOf(
            "192.0.2",
            "192.0.2.256",
            "192.0.02.1",
            "192..2.1",
            "192.0.a.1",
            "example.test",
            " 192.0.2.1",
            "192.0.2.1 ",
            "192.0.2.1%eth0",
            "2001:db8::gg",
            "2001:db8::1%lo",
        ).forEach { value ->
            assertThrows(IllegalArgumentException::class.java, { RouteInputs.ip(value) }, value)
        }
    }

    @Test
    fun `rejects malformed address and network prefixes`() {
        listOf("", "192.0.2.1", "192.0.2.1/33", "192.0.2.1/-1", "192.0.2.1/", "192.0.2.1/24/1")
            .forEach { value ->
                assertThrows(IllegalArgumentException::class.java, { RouteInputs.addressPrefix(value) }, value)
            }
        listOf("", "::", "2001:db8::1/129", "2001:db8::1/-1", "2001:db8::1/abc", "2001:db8::1/64/1")
            .forEach { value ->
                assertThrows(IllegalArgumentException::class.java, { RouteInputs.network(value) }, value)
            }
    }

    @Test
    fun `unsupported operating systems fail with a typed route error`() {
        val original = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Plan9")

            val failure = assertThrows(RouteConfigurationException::class.java) {
                PlatformRouteConfigurator().activate(
                    RoutePlan(
                        interfaceName = "ozero-test",
                        tunnelRoutes = listOf("0.0.0.0/0"),
                        bypassRoutes = listOf("198.51.100.1/32"),
                    ),
                )
            }

            assertEquals("Routing is not supported on this operating system", failure.message)
        } finally {
            System.setProperty("os.name", original)
        }
    }
}
