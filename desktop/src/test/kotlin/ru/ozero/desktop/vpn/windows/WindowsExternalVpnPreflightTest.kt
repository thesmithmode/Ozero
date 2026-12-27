package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class WindowsExternalVpnPreflightTest {
    @Test
    fun `unspecified host routes are ignored and repeated routes preserve one owner`() {
        val routes = listOf(
            row(1, "Tun", "Wintun", "0.0.0.0/32", "IPv4"),
            row(1, "Tun", "Wintun", "::/128", "IPv6"),
        )
        assertTrue(WindowsExternalVpnPreflight.parse(routes.joinToString(",", "[", "]")).isEmpty())
        val routed = row(1, "Tun", "Wintun", "0.0.0.0/0", "IPv4")
        assertEquals(
            setOf(DesktopVpnRouteOwner("Tun", "Wintun", 1)),
            WindowsExternalVpnPreflight.parse("[$routed,$routed]"),
        )
    }

    @Test
    fun `invalid adapter labels fail closed`() {
        for (name in listOf("", " ", "x".repeat(513), "\\u0001")) {
            assertThrows(Exception::class.java) {
                WindowsExternalVpnPreflight.parse("[${row(1, name, "Wintun", "0.0.0.0/0", "IPv4")}]")
            }
        }
    }

    private fun row(index: Int, name: String, description: String, prefix: String, family: String) =
        """{"index":$index,"name":"$name","description":"$description","prefix":"$prefix","family":"$family"}"""

    @Test
    fun `active default and split routes retain exact adapter and driver names`() {
        val rows = listOf(
            row(1, "Work WG", "WireGuard Tunnel", "0.0.0.0/1", "IPv4"),
            row(1, "Work WG", "WireGuard Tunnel", "128.0.0.0/1", "2"),
            row(2, "Tailnet", "Tailscale Tunnel", "100.128.0.0/10", "IPv4"),
            row(3, "CloudflareWARP", "Cloudflare WARP Interface", "2606:4700::/32", "IPv6"),
            row(4, "Amnezia", "AmneziaWG Tunnel", "::/0", "23"),
            row(5, "OpenVPN", "TAP-Windows Adapter V9", "10.10.0.0/16", "IPv4"),
            row(6, "Custom", "Wintun Userspace Tunnel", "2001:db8::/32", "IPv6"),
        )
        val actual = WindowsExternalVpnPreflight.parse(rows.joinToString(",", "[", "]"))
        assertEquals(
            setOf(
                DesktopVpnRouteOwner("Work WG", "WireGuard Tunnel", 1),
                DesktopVpnRouteOwner("Tailnet", "Tailscale Tunnel", 2),
                DesktopVpnRouteOwner("CloudflareWARP", "Cloudflare WARP Interface", 3),
                DesktopVpnRouteOwner("Amnezia", "AmneziaWG Tunnel", 4),
                DesktopVpnRouteOwner("OpenVPN", "TAP-Windows Adapter V9", 5),
                DesktopVpnRouteOwner("Custom", "Wintun Userspace Tunnel", 6),
            ),
            actual,
        )
    }

    @Test
    fun `link local multicast and loopback alone do not constitute routed conflicts`() {
        val rows = listOf(
            row(1, "Tun", "Wintun", "169.254.0.0/16", "IPv4"),
            row(1, "Tun", "Wintun", "224.0.0.0/4", "IPv4"),
            row(1, "Tun", "Wintun", "127.0.0.0/8", "IPv4"),
            row(1, "Tun", "Wintun", "fe80::/10", "IPv6"),
            row(1, "Tun", "Wintun", "ff00::/8", "IPv6"),
            row(1, "Tun", "Wintun", "::1/128", "IPv6"),
        )
        assertTrue(WindowsExternalVpnPreflight.parse(rows.joinToString(",", "[", "]")).isEmpty())
    }

    @Test
    fun `only exact Tailscale CGNAT and ULA prefixes are excluded`() {
        fun owner(prefix: String, family: String = "IPv4"): Boolean =
            WindowsExternalVpnPreflight.parse("[${row(2, "Tailnet", "Tailscale Tunnel", prefix, family)}]").isNotEmpty()

        assertTrue(owner("100.63.0.0/16"))
        assertTrue(!owner("100.64.0.0/10"))
        assertTrue(!owner("100.127.0.0/16"))
        assertTrue(owner("100.128.0.0/10"))
        assertTrue(owner("100.0.0.0/9"))
        assertTrue(owner("0.0.0.0/0"))
        assertTrue(!owner("fd7a:115c:a1e0::/48", "IPv6"))
        assertTrue(owner("fd7a:115c:a1e1::/48", "IPv6"))
        assertTrue(owner("fd7a:115c:a1e0::/47", "IPv6"))
        assertTrue(owner("::/0", "IPv6"))
    }

    @Test
    fun `malformed routes and ambiguous adapter identities fail closed`() {
        val bad = listOf(
            row(1, "Tun", "Wintun", "not-a-prefix", "IPv4"),
            row(1, "Tun", "Wintun", "::/0", "IPv4"),
            row(0, "Tun", "Wintun", "::/0", "IPv6"),
            row(1, "Tun", "Wintun", "::/0", "unknown"),
        )
        bad.forEach { value ->
            assertThrows(Exception::class.java) { WindowsExternalVpnPreflight.parse("[$value]") }
        }
        val first = row(7, "Tun", "Wintun", "0.0.0.0/0", "IPv4")
        val conflicting = row(7, "Other", "WireGuard Tunnel", "::/0", "IPv6")
        assertThrows(Exception::class.java) { WindowsExternalVpnPreflight.parse("[$first,$conflicting]") }
    }

    @Test
    fun `probe uses active routes and does not mutate adapters or services`() {
        val script = WindowsExternalVpnPreflight.script
        assertTrue(script.contains("-PolicyStore ActiveStore"))
        assertTrue(script.contains("Status -eq 'Up'"))
        assertTrue(script.contains("InterfaceType -in @(23, 131)"))
        assertTrue(script.contains("RAS owners stay visible for manual handling"))
        assertTrue(!script.contains("Get-VpnConnection"))
        listOf("Stop-Service", "Disable-NetAdapter", "Remove-NetRoute", "rasdial.exe").forEach {
            assertTrue(!script.contains(it))
        }
    }
}
