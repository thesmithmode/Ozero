package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnTakeoverDetectorTest {
    private val existing = DesktopVpnRouteOwner("tun0", "tun0")
    private val incoming = DesktopVpnRouteOwner("tun1", "tun1")

    private fun linuxSnapshot(
        ipv4: String,
        ipv6: String,
        lookup: (String) -> String,
    ): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.linux { arguments ->
        when (arguments) {
            listOf("ip", "-j", "-d", "link", "show") ->
                """[{"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"tun1","flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
            listOf("ip", "-j", "-4", "route", "show", "table", "all") -> ipv4
            listOf("ip", "-j", "-6", "route", "show", "table", "all") -> ipv6
            else -> {
                require(arguments.take(2) == listOf("ip", "-j") && arguments[3] == "route" && arguments[4] == "get")
                lookup(arguments.last())
            }
        }
    }

    @Test
    fun `Karing policy table is selected with IPv4 only`() {
        val lookedUp = mutableListOf<String>()
        val owners = linuxSnapshot(
            """[{"dst":"default","dev":"tun0","gateway":"10.20.0.2","table":2022}]""",
            "[]",
        ) { address ->
            lookedUp += address
            """[{"dev":"tun0","table":2022}]"""
        }
        assertEquals(setOf(existing), owners)
        assertEquals(listOf("1.1.1.1", "149.112.112.112"), lookedUp)
    }

    @Test
    fun `split defaults must select the tunnel for both IPv4 halves`() {
        val routes = """[{"dst":"0.0.0.0/1","dev":"tun0"},{"dst":"128.0.0.0/1","dev":"tun0"}]"""
        val owners = linuxSnapshot(routes, "[]") { address ->
            if (address == "1.1.1.1") """[{"dev":"tun0"}]""" else """[{"dev":"eth0"}]"""
        }
        assertTrue(owners.isEmpty())
    }

    @Test
    fun `failed route lookup is unavailable rather than an empty snapshot`() {
        assertThrows(IOException::class.java) {
            linuxSnapshot("""[{"dst":"default","dev":"tun0"}]""", "[]") {
                throw IOException("Route lookup failed")
            }
        }
    }

    @Test
    fun `selection in one address family cannot qualify a default in another`() {
        val owners = linuxSnapshot(
            """[{"dst":"default","dev":"tun0"},{"dst":"default","dev":"tun1"}]""",
            """[{"dst":"2001:db8::/32","dev":"tun0"},{"dst":"::/0","dev":"tun1"}]""",
        ) { address ->
            if (address.contains(':')) """[{"dev":"tun0"}]""" else """[{"dev":"eth0"}]"""
        }
        assertTrue(owners.isEmpty())
    }

    @Test
    fun `split tunnel routes alone do not trigger route lookups`() {
        val owners = linuxSnapshot(
            """[{"dst":"10.0.0.0/8","dev":"tun0"}]""",
            """[{"dst":"2001:db8::/32","dev":"tun0"}]""",
        ) { error("Unexpected lookup") }
        assertTrue(owners.isEmpty())
    }

    @Test
    fun `existing VPN and transient changes do not disconnect`() {
        val detector = DesktopVpnTakeoverDetector()
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertNull(detector.observe(null))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertEquals(incoming, detector.observe(setOf(existing, incoming)))
    }

    @Test
    fun `unavailable initial snapshot cannot establish a takeover`() {
        val detector = DesktopVpnTakeoverDetector()
        assertNull(detector.observe(null))
        assertNull(detector.observe(setOf(incoming)))
        assertNull(detector.observe(setOf(incoming)))
    }

    @Test
    fun `failed probe breaks confirmation without replacing the baseline`() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(setOf(existing))
        detector.observe(setOf(existing, incoming))
        assertNull(detector.observe(null))
        assertNull(detector.observe(setOf(existing, incoming)))
        assertEquals(incoming, detector.observe(setOf(existing, incoming)))
    }

    @Test
    fun `different new owners cannot confirm each other`() {
        val detector = DesktopVpnTakeoverDetector()
        detector.observe(emptySet())
        assertNull(detector.observe(setOf(existing)))
        assertNull(detector.observe(setOf(incoming)))
        assertEquals(incoming, detector.observe(setOf(incoming)))
    }

    @Test
    fun `confirmation is requested only for a newly selected owner`() {
        val detector = DesktopVpnTakeoverDetector()
        assertFalse(detector.needsConfirmation)
        detector.observe(setOf(existing))
        assertFalse(detector.needsConfirmation)
        detector.observe(setOf(existing, incoming))
        assertTrue(detector.needsConfirmation)
        detector.observe(null)
        assertFalse(detector.needsConfirmation)
    }

    @Test
    fun `IPv6 default and split routes qualify independently of IPv4 routes`() {
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/0")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/1", "8000::/1")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("::/1", "2001:db8::/32")))
    }

    @Test
    fun `only default and paired split routes cover the internet`() {
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("default")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/0")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/0")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/1", "128.0.0.0/1")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/1", "8000::/1")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/1", "192.168.0.0/16")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("10.0.0.0/8")))
        assertFalse(DesktopVpnRoutes.coversDefault(emptySet()))
    }
}
