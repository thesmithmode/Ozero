package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopVpnDualFamilyOwnershipTest {
    private fun snapshot(
        ipv6Device: String,
        marked: Boolean = false,
        markedDevice: (String) -> String = { "tun0" },
    ): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.linux { command ->
        when {
            command == listOf("ip", "-j", "-d", "link", "show") ->
                """[{"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"wg0","flags":["UP"],"linkinfo":{"info_kind":"wireguard"}}]"""
            command == listOf("ip", "-j", "-4", "route", "show", "table", "all") ->
                if (marked) {
                    """[{"dst":"default","dev":"tun0","table":2022},
                        {"dst":"default","dev":"wg0","table":2023}]"""
                } else {
                    """[{"dst":"default","dev":"tun0"}]"""
                }
            command == listOf("ip", "-j", "-6", "route", "show", "table", "all") ->
                if (marked) "[]" else """[{"dst":"default","dev":"$ipv6Device"}]"""
            command[3] == "rule" ->
                if (marked) {
                    """[{"fwmark":8227,"table":2022},{"fwmark":8227,"table":2023}]"""
                } else {
                    "[]"
                }
            else -> {
                require(command[3] == "route" && command[4] == "get")
                if ("mark" in command) {
                    val device = markedDevice(command[5])
                    val table = if (device == "tun0") 2022 else 2023
                    """[{"dev":"$device","table":$table}]"""
                } else {
                    val device = if (command[2] == "-4") "tun0" else ipv6Device
                    if (marked) """[{"dev":"eth0"}]""" else """[{"dev":"$device"}]"""
                }
            }
        }
    }

    @Test
    fun `both address families report each selected tunnel owner`() {
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "tun0")), snapshot("tun0"))
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "tun0"), DesktopVpnRouteOwner("wg0", "wg0")), snapshot("wg0"))
    }

    @Test
    fun `marked probes report every selected tunnel with a matching table`() {
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "tun0")), snapshot("tun0", marked = true))
        val actual = snapshot("tun0", marked = true) { address -> if (address == "1.1.1.1") "tun0" else "wg0" }
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "tun0"), DesktopVpnRouteOwner("wg0", "wg0")), actual)
    }
}
