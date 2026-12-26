package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingAddresses
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RoutingAddressCanonicalizationTest {
    @Test
    fun rejectsMissingOrNonDecimalIpv4OctetsWithoutChangingTheAddressFamily() {
        listOf("10..2.3", "10.0.1.", ".1.2.3", "1.2.a.4", "10.0.1.+2", "1.2.3.４").forEach { value ->
            assertFailsWith<IllegalArgumentException>(value) { RoutingAddresses.ip(value) }
        }
        assertEquals("10.0.2.3", RoutingAddresses.ip("10.0.2.3").literal)
    }

    @Test
    fun compressionUsesTheLongestZeroRunAndPreservesTheFirstTie() {
        val cases = mapOf(
            "2001:0:0:4:0:0:7:8" to "2001::4:0:0:7:8",
            "2001:0:0:4:0:0:0:8" to "2001:0:0:4::8",
            "2001:0:0:0:5:0:0:8" to "2001::5:0:0:8",
            "0:0:0:0:0:0:0:0" to "::",
        )
        cases.forEach { (input, expected) ->
            val canonical = RoutingAddresses.ip(input)
            assertEquals(expected, canonical.literal)
            assertEquals(6, canonical.family)
            assertEquals(canonical, RoutingAddresses.ip(expected))
        }
    }
}
