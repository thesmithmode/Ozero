package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopVpnMarkedRouteTest {
    private fun snapshot(
        rule: String = """{"priority":9001,"src":"all","fwmark":"0x2023","table":2022}""",
        secondDevice: String = "tun0",
        secondTable: Int = 2022,
    ): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.linux { command ->
        when (command) {
            listOf("ip", "-j", "-d", "link", "show") ->
                """[{"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"tun1","flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
            listOf("ip", "-j", "-4", "route", "show", "table", "all") ->
                """[{"dst":"default","dev":"tun0","table":2022},
                    {"dst":"default","dev":"tun1","table":2024}]"""
            listOf("ip", "-j", "-6", "route", "show", "table", "all") -> "[]"
            listOf("ip", "-j", "-4", "rule", "show") -> "[$rule]"
            else -> markedLookup(command, secondDevice, secondTable)
        }
    }

    private fun markedLookup(command: List<String>, secondDevice: String, secondTable: Int): String {
        require(command.take(5) == listOf("ip", "-j", "-4", "route", "get"))
        if ("mark" !in command) return """[{"dev":"eth0"}]"""
        require(command.takeLast(2) == listOf("mark", "0x2023"))
        val first = command[5] == "1.1.1.1"
        val device = if (first) "tun0" else secondDevice
        val table = if (first) 2022 else secondTable
        return """[{"dev":"$device","table":$table}]"""
    }

    @Test
    fun markedPolicyRouteFindsTunnelBehindPhysicalDefault() {
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "tun0")), snapshot())
    }

    @Test
    fun restrictedOrDifferentRulesDoNotIdentifyTunnel() {
        for (rule in listOf(
            """{"fwmark":"0x2024","table":2022}""",
            """{"fwmark":"0x2023","fwmask":"0xff","table":2022}""",
            """{"fwmark":"0x2023","src":"10.0.0.0/8","table":2022}""",
            """{"fwmark":"0x2023","iif":"eth0","table":2022}""",
            """{"fwmark":"0x2023","table":254}""",
        )) {
            assertEquals(emptySet<DesktopVpnRouteOwner>(), snapshot(rule))
        }
    }

    @Test
    fun divergentMarkedRoutesOrTablesAreUnavailable() {
        assertThrows(IllegalArgumentException::class.java) { snapshot(secondDevice = "tun1") }
        assertThrows(IllegalArgumentException::class.java) { snapshot(secondTable = 2024) }
    }
}
