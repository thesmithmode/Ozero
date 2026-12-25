package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopVpnDualStackPolicyTest {
    private fun snapshot(ipv6Device: String): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.linux { command ->
        when (command) {
            listOf("ip", "-j", "-d", "link", "show") ->
                """[{"ifname":"tun0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"tun1","flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
            listOf("ip", "-j", "-4", "route", "show", "table", "all") ->
                """[{"dst":"default","dev":"tun0","table":2022}]"""
            listOf("ip", "-j", "-6", "route", "show", "table", "all") ->
                """[{"dst":"::/1","dev":"$ipv6Device","table":2022},
                    {"dst":"8000::/1","dev":"$ipv6Device","table":2022}]"""
            listOf("ip", "-j", "-4", "rule", "show"),
            listOf("ip", "-j", "-6", "rule", "show") ->
                """[{"priority":9000,"src":"all","table":2022}]"""
            else -> routeLookup(command, ipv6Device)
        }
    }

    private fun routeLookup(command: List<String>, ipv6Device: String): String {
        require(command.size == 6)
        require(command[2] in setOf("-4", "-6"))
        require(command.take(5) == listOf("ip", "-j", command[2], "route", "get"))
        val device = if (command[2] == "-4") "tun0" else ipv6Device
        return """[{"dev":"$device","table":2022}]"""
    }

    @Test
    fun unmarkedDefaultAndSplitRoutesCanBelongToOneTunnel() {
        assertEquals(setOf(DesktopVpnRouteOwner("tun0", "tun0")), snapshot("tun0"))
    }

    @Test
    fun differentUnmarkedTunnelOwnersAreBothReported() {
        assertEquals(
            setOf(DesktopVpnRouteOwner("tun0", "tun0"), DesktopVpnRouteOwner("tun1", "tun1")),
            snapshot("tun1"),
        )
    }
}
