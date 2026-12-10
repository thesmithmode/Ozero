package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardUnrestrictedNetworksTest {
    @Test
    fun `empty protected network list blocks all non tunnel traffic in both families`() {
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            interfaceLuidResolver = { it.toLong() * 100 },
        )

        assertEquals(12, filters.size)
        val outboundBlocks = filters.filter { it.label.startsWith("block non-tunnel IPv") }
        val transportBlocks = filters.filter { it.label.startsWith("block non-tunnel TCP/UDP IPv") }
        assertEquals(
            setOf("block non-tunnel IPv4 egress", "block non-tunnel IPv6 egress"),
            outboundBlocks.map { it.label }.toSet(),
        )
        assertEquals(
            setOf("block non-tunnel TCP/UDP IPv4 egress", "block non-tunnel TCP/UDP IPv6 egress"),
            transportBlocks.map { it.label }.toSet(),
        )
        (outboundBlocks + transportBlocks).forEach { filter ->
            assertEquals(WindowsEgressGuard.FWP_ACTION_BLOCK, filter.action)
            assertTrue(filter.conditions.any { it.value.pointer?.getLong(0L) == 700L })
        }
        assertTrue(filters.any { it.label == "permit tunnel IPv4" })
        assertTrue(filters.any { it.label == "permit tunnel IPv6" })
    }
}
