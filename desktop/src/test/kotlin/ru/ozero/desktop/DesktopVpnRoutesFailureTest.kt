package ru.ozero.desktop

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnRoutesFailureTest {
    @Test
    fun `kernel AmneziaWG route owner retains interface index for confirmed handover`() {
        val owners = DesktopVpnRoutes.linux { command ->
            when {
                "link" in command ->
                    """[{"ifname":"awg0","ifindex":47,"flags":["UP"],"linkinfo":{"info_kind":"amneziawg"}}]"""
                "show" in command && "table" in command && "-4" in command ->
                    """[{"dst":"default","dev":"awg0","table":52}]"""
                "show" in command && "table" in command -> "[]"
                "get" in command -> """[{"dev":"awg0","table":52}]"""
                "rule" in command -> "[]"
                else -> error("Unexpected command: $command")
            }
        }
        assertEquals(setOf(DesktopVpnRouteOwner("awg0", "awg0", 47)), owners)
    }

    @Test
    fun `Linux ip lookup uses only fixed executable paths including usr bin`() {
        assertEquals(
            "/usr/bin/ip",
            DesktopVpnRoutes.linuxIpExecutable { it == java.nio.file.Path.of("/usr/bin/ip") },
        )
        assertEquals("/usr/sbin/ip", DesktopVpnRoutes.linuxIpExecutable { false })
    }

    @Test
    fun `partial routes from separate tables cannot establish tunnel ownership`() {
        val links = """[{"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
        for (sameTable in listOf(false, true)) {
            val secondTable = if (sameTable) 100 else 101
            val owners = DesktopVpnRoutes.linux { command ->
                when {
                    "link" in command -> links
                    "show" in command && "table" in command && "-4" in command ->
                        """[{"dst":"0.0.0.0/1","dev":"tun9","table":100},
                            {"dst":"128.0.0.0/1","dev":"tun9","table":$secondTable}]"""
                    "show" in command && "table" in command -> "[]"
                    "get" in command && "mark" !in command -> """[{"dev":"tun9"}]"""
                    "rule" in command -> "[]"
                    else -> error("Unexpected command: $command")
                }
            }
            val expected = if (sameTable) setOf(DesktopVpnRouteOwner("tun9", "tun9", 9)) else emptySet()
            assertEquals(expected, owners)
        }
    }

    @Test
    fun `split defaults must cover the entire address family without gaps`() {
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/1", "128.0.0.0/1")))
        assertTrue(DesktopVpnRoutes.coversDefault(setOf("::/1", "8000::/1")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("0.0.0.0/1", "128.0.0.0/2")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("::/1", "8000::/2")))
        assertFalse(DesktopVpnRoutes.coversDefault(setOf("999.0.0.0/0", "bad/0", "::/129")))
    }

    @Test
    fun `missing route lookup cannot establish tunnel ownership`() {
        val links = """[{"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
        val routes = """[{"dst":"default","dev":"tun9"}]"""
        assertThrows(IllegalArgumentException::class.java) {
            DesktopVpnRoutes.linux { command ->
                when (command) {
                    listOf("ip", "-j", "-d", "link", "show") -> links
                    listOf("ip", "-j", "-4", "route", "show", "table", "all") -> routes
                    listOf("ip", "-j", "-6", "route", "show", "table", "all") -> "[]"
                    listOf("ip", "-j", "-4", "route", "get", "1.1.1.1") -> """[{"dev":"tun9"}]"""
                    listOf("ip", "-j", "-4", "route", "get", "149.112.112.112") -> "[]"
                    else -> error("Unexpected command: $command")
                }
            }
        }
    }

    @Test
    fun `ipv4 only host skips unavailable ipv6 lookups`() {
        var ipv6Lookups = 0
        val owners = DesktopVpnRoutes.linux { command ->
            when {
                "link" in command -> """[{"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                "show" in command && "table" in command && "-4" in command -> """[{"dst":"default","dev":"tun9"}]"""
                "show" in command && "table" in command && "-6" in command ->
                    """[{"dst":"::/0","dev":"tun9","table":100}]"""
                "get" in command && "-6" in command -> {
                    ipv6Lookups++
                    throw DesktopVpnRoutes.Ipv6RouteLookupUnavailable()
                }
                "get" in command -> """[{"dev":"tun9"}]"""
                "rule" in command -> "[]"
                else -> error("Unexpected command: $command")
            }
        }
        assertEquals(setOf(DesktopVpnRouteOwner("tun9", "tun9", 9)), owners)
        assertEquals(2, ipv6Lookups)
    }

    @Test
    fun `mixed tunnel and physical lookups retain selected tunnel owner`() {
        val owners = DesktopVpnRoutes.linux { command ->
            when {
                "link" in command -> """[{"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                "show" in command && "table" in command && "-4" in command -> """[{"dst":"default","dev":"tun9"}]"""
                "show" in command && "table" in command -> "[]"
                "get" in command && "1.1.1.1" in command -> """[{"dev":"tun9"}]"""
                "get" in command -> """[{"dev":"eth0"}]"""
                "rule" in command -> "[]"
                else -> error("Unexpected command: $command")
            }
        }
        assertEquals(setOf(DesktopVpnRouteOwner("tun9", "tun9", 9)), owners)
    }

    @Test
    fun `different tunneled route lookups return all selected owners`() {
        val owners = DesktopVpnRoutes.linux { command ->
            when {
                "link" in command ->
                    """[
                    {"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"tun10","ifindex":10,"flags":["UP"],"linkinfo":{"info_kind":"wireguard"}}
                ]"""
                "show" in command && "table" in command && "-4" in command ->
                    """[
                    {"dst":"default","dev":"tun9"}, {"dst":"default","dev":"tun10"}
                ]"""
                "show" in command && "table" in command -> "[]"
                "get" in command && "1.1.1.1" in command -> """[{"dev":"tun9"}]"""
                "get" in command -> """[{"dev":"tun10"}]"""
                "rule" in command -> "[]"
                else -> error("Unexpected command: $command")
            }
        }
        assertEquals(
            setOf(DesktopVpnRouteOwner("tun9", "tun9", 9), DesktopVpnRouteOwner("tun10", "tun10", 10)),
            owners,
        )
    }

    @Test
    fun `repeated consistent evidence identifies a tunnel without executing commands`() {
        val owners = DesktopVpnRoutes.linux { command ->
            when {
                "link" in command -> """[{"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                "show" in command && "table" in command ->
                    if ("-4" in command) """[{"dst":"default","dev":"tun9"}]""" else "[]"
                "get" in command -> """[{"dev":"tun9"}]"""
                "rule" in command -> JSONArray().toString()
                else -> error("Unexpected command: $command")
            }
        }
        assertEquals(setOf(DesktopVpnRouteOwner("tun9", "tun9", 9)), owners)
    }

    @Test
    fun onlyUpNamedTunnelKindsCanOwnRoutes() {
        val cases = listOf(
            """{"ifname":"tun9","flags":["UP"],"linkinfo":{"info_kind":"tun"}}""" to true,
            """{"ifname":"tun9","flags":["UP"],"linkinfo":{"info_kind":"wireguard"},"ifindex":9}""" to true,
            """{"ifname":"tun9","flags":["DOWN"],"linkinfo":{"info_kind":"tun"}}""" to false,
            """{"ifname":"tun9","linkinfo":{"info_kind":"tun"}}""" to false,
            """{"ifname":"tun9","flags":["UP"],"linkinfo":{"info_kind":"veth"}}""" to false,
            """{"ifname":"","flags":["UP"],"linkinfo":{"info_kind":"tun"}}""" to false,
        )
        for ((link, accepted) in cases) {
            val owners = DesktopVpnRoutes.linux { command ->
                when {
                    "link" in command -> "[$link]"
                    "table" in command && "-4" in command -> """[{"dst":"default","dev":"tun9"}]"""
                    "table" in command -> "[]"
                    "get" in command -> """[{"dev":"tun9"}]"""
                    "rule" in command -> "[]"
                    else -> error("Unexpected command: $command")
                }
            }
            assertEquals(accepted, owners.isNotEmpty(), link)
        }
    }

    @Test
    fun emptyMalformedAndMultipleDeviceLookupsFailClosed() {
        val lookups = listOf(
            "[]",
            """[{"dev":""}]""",
            """[{"dev":"tun9"},{"dev":"eth0"}]""",
            """[{"other":"tun9"}]""",
        )
        for (lookup in lookups) {
            assertThrows(RuntimeException::class.java) {
                DesktopVpnRoutes.linux { command ->
                    when {
                        "link" in command ->
                            """[{"ifname":"tun9","flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                        "table" in command && "-4" in command -> """[{"dst":"default","dev":"tun9"}]"""
                        "table" in command -> "[]"
                        "get" in command -> lookup
                        else -> error("Unexpected command: $command")
                    }
                }
            }
        }
    }
}
