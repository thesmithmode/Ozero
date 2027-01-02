package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsEgressPacketConditionRegressionTest {
    @Test
    fun `packet layer filters use conditions supported by Windows`() {
        val policies = listOf(
            WindowsEgressGuard.buildFiltersForTest(
                tunnelInterfaceIndex = 7,
                permittedEgressInterfaceIndices = emptyList(),
                bypassEndpoints = emptyList(),
                protectedNetworks = emptyList(),
                interfaceLuidResolver = { it.toLong() },
            ),
            WindowsEgressGuard.buildFiltersForTest(
                tunnelInterfaceIndex = 7,
                permittedEgressInterfaceIndices = emptyList(),
                bypassEndpoints = emptyList(),
                protectedNetworks = listOf("10.20.0.0/16", "2001:db8:1234::/48"),
                interfaceLuidResolver = { it.toLong() },
            ),
            WindowsEgressGuard.buildTransferFiltersForTest(),
        )
        val packetLayers = setOf(
            WindowsEgressGuard.layerOutboundV4.toString(),
            WindowsEgressGuard.layerOutboundV6.toString(),
        )
        val packets = policies.flatten().filter { it.layer.toString() in packetLayers }
        assertEquals(packetLayers, packets.map { it.layer.toString() }.toSet())
        for (filter in packets) {
            assertFalse(
                filter.conditions.any { it.fieldKey.toString() == WindowsEgressGuard.conditionProtocol.toString() },
                "IP protocol is unavailable at the outbound IP packet layer: ${filter.label}",
            )
        }
    }

    @Test
    fun `dynamic packet permits retain both exact addresses and interface alongside the full transport tuple`() {
        val flows = listOf(
            WindowsEgressGuard.DirectFlow(
                3, "192.168.1.10", 50000, "8.8.8.8", 443, 6,
            ) to WindowsEgressGuard.layerOutboundV4,
            WindowsEgressGuard.DirectFlow(
                3, "2606:4700:4700::1001", 50000, "2606:4700:4700::1111", 53, 17,
            ) to WindowsEgressGuard.layerOutboundV6,
        )
        for ((flow, layer) in flows) {
            val transport = WindowsWfpConditions.buildDirectFlowPermit(7, flow, 1234)
            val filters = scopedFlowFilters(transport)
            assertEquals(2, filters.size)
            assertSame(transport, filters.first())
            val packet = filters.last()
            assertSame(layer, packet.layer)
            assertNotEquals(transport.key, packet.key)
            assertEquals(0, packet.flags)
            assertEquals(WindowsEgressGuard.FWP_ACTION_PERMIT, packet.action)
            assertEquals(listOf(0, 1, 3).map { transport.conditions[it] }, packet.conditions)
            for (missing in transport.conditions) {
                assertThrows(IllegalArgumentException::class.java) {
                    scopedFlowFilters(transport.copy(conditions = transport.conditions - missing))
                }
            }
        }
    }

    @Test
    fun `a TCP lease keeps exact ports and protocol alongside the non tunnel transport block`() {
        with(WindowsEgressGuard) {
            val flow = WindowsEgressGuard.DirectFlow(3, "192.168.1.10", 50000, "8.8.8.8", 443, 6)
            val permit = WindowsWfpConditions.buildDirectFlowPermit(7, flow, 3L)
            val policy = buildFiltersForTest(
                tunnelInterfaceIndex = 7,
                permittedEgressInterfaceIndices = emptyList(),
                bypassEndpoints = emptyList(),
                protectedNetworks = emptyList(),
                interfaceLuidResolver = { it.toLong() },
            )
            val block = policy.single { it.layer === permit.layer && it.action == FWP_ACTION_BLOCK }
            assertEquals(listOf(conditionLocalInterface, conditionFlags), block.conditions.map { it.fieldKey })
            assertEquals(listOf(FWP_MATCH_NOT_EQUAL, FWP_MATCH_FLAGS_NONE_SET), block.conditions.map { it.matchType })
            val active = scopedFlowFilters(permit).single { it.layer === permit.layer }
            val fields = active.conditions.associateBy { it.fieldKey }
            assertEquals(6, fields.getValue(conditionProtocol).value.uint8.toInt())
            assertEquals(443, fields.getValue(conditionRemotePort).value.uint16.toInt())
            assertEquals(50000, fields.getValue(conditionLocalPort).value.uint16.toInt() and 0xffff)
            assertEquals(setOf(FWP_MATCH_EQUAL), active.conditions.map { it.matchType }.toSet())
        }
    }
}
