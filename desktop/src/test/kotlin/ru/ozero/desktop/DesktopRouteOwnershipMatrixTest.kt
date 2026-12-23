package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopRouteOwnershipMatrixTest {
    @Test
    fun `windows never combines prefixes from different interfaces or families`() {
        val rows = """
            [
              {"name":"tun0","description":"VPN","index":7,"prefix":"0.0.0.0/1","family":"IPv4"},
              {"name":"tun0","description":"VPN","index":7,"prefix":"8000::/1","family":"IPv6"},
              {"name":"tun1","description":"Other","index":8,"prefix":"128.0.0.0/1","family":"IPv4"},
              {"name":"tun0","description":"VPN","index":7,"prefix":"::/1","family":"unknown"}
            ]
        """.trimIndent()
        assertTrue(DesktopVpnRoutes.windows { rows }.isEmpty())
        val complete = rows.replace(
            """{"name":"tun0","description":"VPN","index":7,"prefix":"::/1","family":"unknown"}""",
            """{"name":"tun0","description":"VPN","index":7,"prefix":"::/1","family":"IPv6"}""",
        )
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "VPN", 7)), DesktopVpnRoutes.windows { complete })
    }

    @Test
    fun `windows ignores owned interfaces only for takeover and treats missing index as unknown`() {
        val rows = """
            [
              {"name":"ozero0","description":"Ozero","index":4,"prefix":"0.0.0.0/0","family":"IPv4"},
              {"name":"tun0","description":"External","index":0,"prefix":"::/0","family":"IPv6"}
            ]
        """.trimIndent()
        val external = DesktopVpnRouteOwner("tun0", "External")
        assertEquals(setOf(external), DesktopVpnRoutes.windows { rows })
        assertEquals(
            setOf(external, DesktopVpnRouteOwner("ozero0", "Ozero", 4)),
            DesktopVpnRoutes.windows(ignoreKnownInterfaces = false) { rows },
        )
    }

    @Test
    fun `prefix coverage handles overlapping non aligned ranges and invalid gaps`() {
        val halves = setOf("0.0.0.0/2", "64.0.0.0/2", "128.0.0.0/1", "32.0.0.0/3")
        assertTrue(DesktopVpnRoutes.coversDefault(halves))
        assertFalse(DesktopVpnRoutes.coversDefault(halves - "64.0.0.0/2"))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/2", "4000::/2", "8000::/1")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("::/2", "4000::/2", "8000::/2", "ffff::/129")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("localhost/0", "256.0.0.0/0", "1.2.3/0")))
    }

    @Test
    fun `unavailable observations reset confirmation without forgetting the baseline`() {
        val old = DesktopVpnRouteOwner("tun0", "old", 2)
        val new = DesktopVpnRouteOwner("tun0", "new", 3)
        val detector = DesktopVpnTakeoverDetector(setOf(old))
        assertNull(detector.observe(setOf(new)))
        assertTrue(detector.needsConfirmation)
        assertNull(detector.observe(null))
        assertFalse(detector.needsConfirmation)
        assertNull(detector.observe(setOf(new)))
        assertEquals(new, detector.observe(setOf(new)))
        assertNull(detector.observe(setOf(old)))
    }

    @Test
    fun `restricted marked rules cannot identify an otherwise unselected tunnel`() {
        val rules = listOf(
            """{"fwmark":8227,"table":2022,"iif":"eth0"}""",
            """{"fwmark":8227,"table":2022,"src":"192.168.0.0/16"}""",
            """{"fwmark":8227,"table":2022,"fwmask":"0xffffff00"}""",
        )
        for (rule in rules) {
            var markedLookups = 0
            val owners = DesktopVpnRoutes.linux { command ->
                when {
                    "link" in command ->
                        """[{"ifname":"tun0","ifindex":8,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                    "table" in command && "-4" in command ->
                        """[{"dst":"default","dev":"tun0","table":2022}]"""
                    "table" in command -> "[]"
                    "rule" in command -> "[$rule]"
                    "mark" in command -> {
                        markedLookups++
                        """[{"dev":"tun0","table":2022}]"""
                    }
                    "get" in command -> """[{"dev":"eth0"}]"""
                    else -> error("Unexpected command: $command")
                }
            }
            assertTrue(owners.isEmpty())
            assertEquals(0, markedLookups)
        }
    }

    @Test
    fun `inconsistent marked route lookups fail closed`() {
        var markedLookups = 0
        assertThrows(IllegalArgumentException::class.java) {
            DesktopVpnRoutes.linux { command ->
                when {
                    "link" in command ->
                        """[{"ifname":"tun0","ifindex":8,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                    "table" in command && "-4" in command ->
                        """[{"dst":"default","dev":"tun0","table":2022}]"""
                    "table" in command -> "[]"
                    "rule" in command -> """[{"fwmark":8227,"table":2022}]"""
                    "mark" in command -> {
                        markedLookups++
                        val table = if (markedLookups == 1) 2022 else 2023
                        """[{"dev":"tun0","table":$table}]"""
                    }
                    "get" in command -> """[{"dev":"eth0"}]"""
                    else -> error("Unexpected command: $command")
                }
            }
        }
        assertEquals(2, markedLookups)
    }
}
