package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopVpnMarkedRouteBoundaryTest {
    private fun snapshot(
        rule: String,
        table: String = "2022",
        lookupTable: String = table,
        lookupDevice: String = "tun0",
        ipv6: Boolean = false,
    ): Set<DesktopVpnRouteOwner> {
        val family = if (ipv6) "-6" else "-4"
        val prefix = if (ipv6) "::/0" else "0.0.0.0/0"
        return DesktopVpnRoutes.linux { command ->
            when (command) {
                listOf("ip", "-j", "-d", "link", "show") ->
                    """[{"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                listOf("ip", "-j", "-4", "route", "show", "table", "all"),
                listOf("ip", "-j", "-6", "route", "show", "table", "all"),
                -> if (command[2] == family) {
                    """[{"dst":"$prefix","dev":"tun0","table":$table}]"""
                } else {
                    "[]"
                }
                listOf("ip", "-j", family, "rule", "show") -> "[$rule]"
                else -> {
                    require(command.take(5) == listOf("ip", "-j", family, "route", "get"))
                    if ("mark" in command) {
                        require(command.takeLast(2) == listOf("mark", "0x2023"))
                        """[{"dev":"$lookupDevice","table":$lookupTable}]"""
                    } else {
                        """[{"dev":"eth0"}]"""
                    }
                }
            }
        }
    }

    @Test
    fun fullWidthMarkAndNumericTableAreRecognizedForBothFamilies() {
        val rule = """{"priority":9001,"src":"all","dst":"all","fwmark":8227,"fwmask":"0xffffffff","table":"2022"}"""
        for (ipv6 in listOf(false, true)) {
            assertEquals(
                setOf(DesktopVpnRouteOwner("tun0", "tun0")),
                snapshot(rule, ipv6 = ipv6),
            )
        }
    }

    @Test
    fun invalidMarkAndTableValuesCannotIdentifyATunnel() {
        val rules = listOf(
            """{"fwmark":"0x100002023","table":2022}""",
            """{"fwmark":-1,"table":2022}""",
            """{"fwmark":"8227","fwmask":"4294967296","table":2022}""",
            """{"fwmark":"8227","table":"main"}""",
            """{"fwmark":"8227","table":255}""",
            """{"fwmark":"8227","table":253}""",
            """{"fwmark":"8227","table":0}""",
            """{"fwmark":"8227","dst":"10.0.0.0/8","table":2022}""",
        )
        for (rule in rules) {
            assertEquals(emptySet<DesktopVpnRouteOwner>(), snapshot(rule))
        }
    }

    @Test
    fun markedLookupMustMatchBothDeviceAndTable() {
        val rule = """{"fwmark":"0x2023","table":2022}"""
        assertThrows(IllegalArgumentException::class.java) {
            snapshot(rule, lookupDevice = "tun1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            snapshot(rule, lookupTable = "2023")
        }
        assertThrows(IllegalArgumentException::class.java) {
            snapshot(rule, lookupTable = "null")
        }
    }
}
