package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class DesktopVpnLinuxPolicyBoundaryTest {
    private val tunnel = DesktopVpnRouteOwner("tun0", "tun0")

    private fun snapshot(
        rules: String,
        routes: String = """[{"dst":"default","dev":"tun0","table":2022},
            {"dst":"default","dev":"wg0","table":2024}]""",
        normal: (String) -> String = { """[{"dst":"$it","gateway":"192.0.2.1","dev":"eth0"}]""" },
        marked: (String) -> String = {
            """[{"dst":"$it","dev":"tun0","table":2022,"uid":1000,"cache":[]}]"""
        },
        commands: MutableList<List<String>> = mutableListOf(),
    ): Set<DesktopVpnRouteOwner> = DesktopVpnRoutes.linux { command ->
        commands += command
        when (command) {
            listOf("ip", "-j", "-d", "link", "show") ->
                """[{"ifname":"tun0","flags":["POINTOPOINT","UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"wg0","flags":["UP"],"linkinfo":{"info_kind":"wireguard"}},
                    {"ifname":"ozero0","flags":["UP"],"linkinfo":{"info_kind":"tun"}},
                    {"ifname":"eth0","flags":["UP"],"linkinfo":{"info_kind":"ether"}}]"""
            listOf("ip", "-j", "-4", "route", "show", "table", "all") -> routes
            listOf("ip", "-j", "-6", "route", "show", "table", "all") -> "[]"
            listOf("ip", "-j", "-4", "rule", "show") -> rules
            else -> {
                require(command.take(5) == listOf("ip", "-j", "-4", "route", "get"))
                when (command.drop(6)) {
                    emptyList<String>() -> normal(command[5])
                    listOf("mark", "0x2023") -> marked(command[5])
                    else -> error("Unexpected route lookup")
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rules")
    fun `only complete unrestricted marked rules identify a tunnel`(rule: String, valid: Boolean) {
        val commands = mutableListOf<List<String>>()
        val owners = snapshot("[$rule]", commands = commands)
        assertEquals(if (valid) setOf(tunnel) else emptySet(), owners)
        assertEquals(if (valid) 2 else 0, commands.count { "mark" in it })
        assertTrue(commands.none { it.getOrNull(2) == "-6" && "get" in it })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("badMarkedRoutes")
    fun `marked lookup must identify the same tunnel and table for both destinations`(row: String) {
        val rule = """[{"priority":9001,"src":"all","fwmark":"0x2023","table":2022}]"""
        assertThrows(RuntimeException::class.java) {
            snapshot(
                rule,
                marked = { address ->
                    if (address == "1.1.1.1") """[{"dst":"$address","dev":"tun0","table":2022}]""" else row
                },
            )
        }
    }

    @Test
    fun `unmarked default works without IPv6 and never treats Ozero or a partial foreign route as owner`() {
        val commands = mutableListOf<List<String>>()
        val routes = """[{"dst":"default","dev":"tun0","table":2022},
            {"dst":"default","dev":"ozero0","table":1000},
            {"dst":"10.0.0.0/8","dev":"wg0","table":2024}]"""
        val owners = snapshot(
            """[{"priority":9000,"src":"all","table":2022}]""",
            routes,
            normal = { """[{"dst":"$it","dev":"tun0","table":2022,"uid":1000,"cache":[]}]""" },
            commands = commands,
        )
        assertEquals(setOf(tunnel), owners)
        assertTrue(commands.none { "mark" in it || (it.getOrNull(2) == "-6" && "get" in it) })
    }

    @Test
    fun `mixed physical and ordinary tunnel lookups retain the exact tunnel owner`() {
        val rule = """[{"fwmark":"0x2023","table":2022}]"""
        assertEquals(
            setOf(tunnel),
            snapshot(
                rule,
                normal = { address ->
                    val device = if (address == "1.1.1.1") "eth0" else "tun0"
                    """[{"dst":"$address","dev":"$device"}]"""
                },
            ),
        )
    }

    @Test
    fun `different marked devices in the same table retain both tunnel owners`() {
        val rule = """[{"fwmark":"0x2023","table":2022}]"""
        val routes = """[{"dst":"default","dev":"tun0","table":2022},
            {"dst":"default","dev":"wg0","table":2022}]"""
        assertEquals(
            setOf(tunnel, DesktopVpnRouteOwner("wg0", "wg0")),
            snapshot(
                rule,
                routes,
                marked = { address ->
                    val device = if (address == "1.1.1.1") "tun0" else "wg0"
                    """[{"dst":"$address","dev":"$device","table":2022}]"""
                },
            ),
        )
    }

    @Test
    fun `ordinary and marked routes report each distinct tunnel owner`() {
        val rule = """[{"fwmark":"0x2023","table":2022}]"""
        assertEquals(
            setOf(tunnel, DesktopVpnRouteOwner("wg0", "wg0")),
            snapshot(rule, normal = { address -> """[{"dst":"$address","dev":"wg0"}]""" }),
        )
    }

    companion object {
        @JvmStatic
        fun rules() = listOf(
            Arguments.of(
                """{"priority":9001,"src":"all","dst":"all","fwmark":8227,"fwmask":4294967295,"table":2022}""",
                true,
            ),
            Arguments.of("""{"fwmark":"8227","fwmask":"0xffffffff","table":"0x7e6"}""", true),
            Arguments.of("""{"fwmark":"0x2023","table":"2022"}""", true),
            Arguments.of("""{"fwmark":"0x2023","fwmask":"0xfffffffe","table":2022}""", false),
            Arguments.of("""{"fwmark":"0x2023","fwmask":null,"table":2022}""", false),
            Arguments.of("""{"fwmark":"0x2023/0xffffffff","table":2022}""", false),
            Arguments.of("""{"fwmark":-1,"table":2022}""", false),
            Arguments.of("""{"fwmark":"0x100002023","table":2022}""", false),
            Arguments.of("""{"fwmark":"0x2023","dst":"192.0.2.0/24","table":2022}""", false),
            Arguments.of("""{"fwmark":"0x2023","not":true,"table":2022}""", false),
            Arguments.of("""{"fwmark":"0x2023","uidrange":{"start":0,"end":1000},"table":2022}""", false),
            Arguments.of("""{"fwmark":"0x2023","table":"main"}""", false),
            Arguments.of("""{"fwmark":"0x2023","table":4294967296}""", false),
            Arguments.of("""{"fwmark":"0x2023","table":0}""", false),
            Arguments.of("""{"fwmark":"0x2023","table":253}""", false),
            Arguments.of("""{"fwmark":"0x2023","table":255}""", false),
            Arguments.of("""{"table":2022}""", false),
        )

        @JvmStatic
        fun badMarkedRoutes() = listOf(
            "[]",
            """[{"dst":"149.112.112.112","dev":"eth0","table":2022}]""",
            """[{"dst":"149.112.112.112","dev":"wg0","table":2024}]""",
            """[{"dst":"149.112.112.112","dev":"tun0","table":2024}]""",
            """[{"dst":"149.112.112.112","dev":"tun0"}]""",
            """[{"dst":"149.112.112.112","table":2022}]""",
            """[{"dev":"tun0","table":2022},{"dev":"wg0","table":2024}]""",
        )
    }
}
