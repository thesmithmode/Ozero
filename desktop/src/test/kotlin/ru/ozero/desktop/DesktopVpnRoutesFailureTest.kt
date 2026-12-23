package ru.ozero.desktop

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnRoutesFailureTest {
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
    fun `failed or divergent route lookups cannot establish tunnel ownership`() {
        val links = """[{"ifname":"tun9","ifindex":9,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
        val routes = """[{"dst":"default","dev":"tun9"}]"""
        for (second in listOf("[]", """[{"dev":"eth0"}]""")) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopVpnRoutes.linux { command ->
                    when (command) {
                        listOf("ip", "-j", "-d", "link", "show") -> links
                        listOf("ip", "-j", "-4", "route", "show", "table", "all") -> routes
                        listOf("ip", "-j", "-6", "route", "show", "table", "all") -> "[]"
                        listOf("ip", "-j", "-4", "route", "get", "1.1.1.1") -> """[{"dev":"tun9"}]"""
                        listOf("ip", "-j", "-4", "route", "get", "149.112.112.112") -> second
                        else -> error("Unexpected command: $command")
                    }
                }
            }
        }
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
}
