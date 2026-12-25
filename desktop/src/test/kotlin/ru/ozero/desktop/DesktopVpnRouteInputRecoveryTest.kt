package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnRouteInputRecoveryTest {
    @Test
    fun `malformed policy rule table numbers cannot authorize a marked route takeover`() {
        val rules =
            listOf(
                "null",
                "7",
                "{\"fwmark\":8227,\"table\":-1}",
                "{\"fwmark\":8227,\"table\":-2147483649}",
                "{\"fwmark\":8227,\"table\":4294967296}",
                "{\"fwmark\":8227,\"table\":\"4294967296\"}",
            )
        for (rule in rules) {
            var markedLookups = 0
            val owners =
                DesktopVpnRoutes.linux { command ->
                    when {
                        "link" in command ->
                            """[{"ifname":"tun0","ifindex":8,"flags":["UP"],"linkinfo":{"info_kind":"tun"}}]"""
                        "table" in command && "-4" in command ->
                            """[{"dst":"default","dev":"tun0","table":2022}]"""
                        "table" in command -> "[]"
                        "rule" in command -> "[$rule]"
                        "mark" in command -> {
                            markedLookups++
                            error("Malformed rule cannot authorize an additional lookup")
                        }
                        "get" in command -> """[{"dev":"eth0"}]"""
                        else -> error("Unexpected command")
                    }
                }
            assertTrue(owners.isEmpty(), rule)
            assertEquals(0, markedLookups, rule)
        }
    }

    @Test
    fun `malformed and IPv4 mapped prefix fragments cannot establish default coverage`() {
        for (invalid in listOf("0.0.0.0", "0.0.0.0/no", "x.1.2.3/0", "0.0.0.0/33", ":::/0", "::ffff:192.0.2.1/0")) {
            assertFalse(DesktopVpnRoutes.coversDefault(setOf(invalid)), invalid)
        }
    }
}
