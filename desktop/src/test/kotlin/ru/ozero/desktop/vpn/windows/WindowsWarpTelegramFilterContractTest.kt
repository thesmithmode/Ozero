package ru.ozero.desktop.vpn.windows

import java.net.InetAddress
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpTelegramFilterContractTest {
    @Test
    fun `WARP permit authorizes one exact scoped TCP tuple under the static endpoint deny`() {
        val flow = flow()
        val plannedInterfaces = mapOf(flow.remoteAddress to flow.interfaceIndex)
        WindowsEgressGuard.validateWarpTelegramEndpointsForTest(
            tunnelInterfaceIndex = POLICY_TUNNEL_INTERFACE_INDEX,
            endpoints = listOf(WindowsEgressGuard.WarpTelegramEndpoint(flow.remoteAddress, flow.interfaceIndex)),
        )
        WindowsWfpConditions.validateWarpTelegramFlowForTest(
            flow = flow,
            plannedInterfaces = plannedInterfaces,
            interfaceName = WARP_INTERFACE,
            localAddresses = setOf(flow.localAddress),
        )

        val tuplePermit = WindowsWfpConditions.buildWarpTelegramFlowPermitForTest(flow, WARP_INTERFACE_LUID)
        val staticFilters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = POLICY_TUNNEL_INTERFACE_INDEX,
            permittedEgressInterfaceIndices = listOf(flow.interfaceIndex),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            interfaceLuidResolver = { it.toLong() },
            warpTelegramEndpoints = listOf(
                WindowsEgressGuard.WarpTelegramEndpoint(flow.remoteAddress, flow.interfaceIndex),
            ),
        )
        val endpointDeny = staticFilters.single { it.label.startsWith("block unleased WARP scoped TCP") }

        assertEquals(WindowsEgressGuard.FWP_ACTION_PERMIT, tuplePermit.action)
        assertEquals(15, tuplePermit.weight)
        assertEquals(WindowsEgressGuard.FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT, tuplePermit.flags)
        assertEquals(
            setOf(
                INTERFACE_CONDITION,
                LOCAL_ADDRESS_CONDITION,
                LOCAL_PORT_CONDITION,
                REMOTE_ADDRESS_CONDITION,
                REMOTE_PORT_CONDITION,
                PROTOCOL_CONDITION,
            ),
            tuplePermit.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertEquals(6, tuplePermit.conditions.size)
        assertEquals(
            flow.localPort,
            tuplePermit.conditions.single { it.fieldKey.toString() == LOCAL_PORT_CONDITION }
                .value.uint16.toInt() and 0xFFFF,
        )
        assertEquals(
            flow.remotePort,
            tuplePermit.conditions.single { it.fieldKey.toString() == REMOTE_PORT_CONDITION }
                .value.uint16.toInt() and 0xFFFF,
        )
        assertEquals(
            flow.protocol,
            tuplePermit.conditions.single { it.fieldKey.toString() == PROTOCOL_CONDITION }
                .value.uint8.toInt() and 0xFF,
        )
        assertEquals(
            WARP_INTERFACE_LUID,
            tuplePermit.conditions.single { it.fieldKey.toString() == INTERFACE_CONDITION }
                .value.pointer!!.getLong(0L),
        )
        assertAddressCondition(tuplePermit, LOCAL_ADDRESS_CONDITION, flow.localAddress)
        assertAddressCondition(tuplePermit, REMOTE_ADDRESS_CONDITION, flow.remoteAddress)
        assertEquals(WindowsEgressGuard.FWP_ACTION_BLOCK, endpointDeny.action)
        val bridgePermit = staticFilters.single {
            it.label == "permit bridge TCP/UDP egress interface ${flow.interfaceIndex} IPv4"
        }
        assertTrue(tuplePermit.weight > endpointDeny.weight)
        assertTrue(endpointDeny.weight > bridgePermit.weight)
        assertTrue(staticFilters.all { it.weightType == 1 && it.weight in 0..15 })
        val (nativeFilter, retained) = WindowsEgressGuard.filterStructureForTest(tuplePermit)
        assertEquals(1, nativeFilter.weight.type)
        assertEquals(15, nativeFilter.weight.value.uint8.toInt() and 0xFF)
        java.lang.ref.Reference.reachabilityFence(retained)
        assertTrue(endpointDeny.flags and WindowsEgressGuard.FWPM_FILTER_FLAG_CLEAR_ACTION_RIGHT != 0)
    }

    @Test
    fun `invalid filter weight ranges fail before calling WFP`() {
        val valid = WindowsWfpConditions.buildWarpTelegramFlowPermitForTest(flow(), WARP_INTERFACE_LUID)
        listOf(-1, 16, 255).forEach { weight ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsEgressGuard.filterStructureForTest(valid.copy(weight = weight))
            }
        }
    }

    @Test
    fun `direct WARP endpoint routes may use the owning tunnel adapter`() {
        WindowsEgressGuard.validateWarpTelegramEndpointsForTest(
            tunnelInterfaceIndex = POLICY_TUNNEL_INTERFACE_INDEX,
            endpoints = listOf(
                WindowsEgressGuard.WarpTelegramEndpoint(TELEGRAM_ENDPOINT, POLICY_TUNNEL_INTERFACE_INDEX),
            ),
        )
    }

    @Test
    fun `the pinned Cloudflare DoH endpoint is scoped to the exact WARP TCP 443 flow`() {
        val flow = flow().copy(remoteAddress = "1.1.1.1")
        WindowsEgressGuard.validateWarpTelegramEndpointsForTest(
            tunnelInterfaceIndex = POLICY_TUNNEL_INTERFACE_INDEX,
            endpoints = listOf(WindowsEgressGuard.WarpTelegramEndpoint(flow.remoteAddress, flow.interfaceIndex)),
        )
        WindowsWfpConditions.validateWarpTelegramFlowForTest(
            flow = flow,
            plannedInterfaces = mapOf(flow.remoteAddress to flow.interfaceIndex),
            interfaceName = WARP_INTERFACE,
            localAddresses = setOf(flow.localAddress),
        )

        val permit = WindowsWfpConditions.buildWarpTelegramFlowPermitForTest(flow, WARP_INTERFACE_LUID)
        val endpointDeny = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = POLICY_TUNNEL_INTERFACE_INDEX,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            interfaceLuidResolver = { it.toLong() },
            warpTelegramEndpoints = listOf(
                WindowsEgressGuard.WarpTelegramEndpoint(flow.remoteAddress, flow.interfaceIndex),
            ),
        ).single { it.label.startsWith("block unleased WARP scoped TCP") }

        assertAddressCondition(permit, REMOTE_ADDRESS_CONDITION, "1.1.1.1")
        val port = permit.conditions.single { it.fieldKey.toString() == REMOTE_PORT_CONDITION }
        assertEquals(443, port.value.uint16.toInt() and 0xFFFF)
        assertEquals(WindowsEgressGuard.FWP_ACTION_BLOCK, endpointDeny.action)
        assertTrue(permit.weight > endpointDeny.weight)
        assertThrows(IllegalArgumentException::class.java) {
            WindowsWfpConditions.buildWarpTelegramFlowPermitForTest(
                flow.copy(remoteAddress = "1.0.0.1"),
                WARP_INTERFACE_LUID,
            )
        }
    }

    @Test
    fun `WARP endpoint routes use one selected adapter for the complete endpoint set`() {
        assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.validateWarpTelegramEndpointsForTest(
                tunnelInterfaceIndex = POLICY_TUNNEL_INTERFACE_INDEX,
                endpoints = listOf(
                    WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12),
                    WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.51", 13),
                ),
            )
        }
    }

    @Test
    fun `flow validation rejects arbitrary endpoint port protocol interface and local address`() {
        val valid = flow()
        val plannedInterfaces = mapOf(valid.remoteAddress to valid.interfaceIndex)

        listOf(
            valid.copy(remoteAddress = "1.0.0.1"),
            valid.copy(remotePort = 80),
            valid.copy(protocol = 17),
            valid.copy(interfaceIndex = valid.interfaceIndex + 1),
            valid.copy(interfaceName = "ozeroOther"),
            valid.copy(localPort = 0),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                validate(invalid, plannedInterfaces)
            }
        }

        assertThrows(IllegalArgumentException::class.java) {
            WindowsWfpConditions.validateWarpTelegramFlowForTest(
                flow = valid,
                plannedInterfaces = plannedInterfaces,
                interfaceName = WARP_INTERFACE,
                localAddresses = setOf("10.23.45.68"),
            )
        }
    }

    private fun validate(flow: WindowsEgressGuard.WarpTelegramFlow, plannedInterfaces: Map<String, Int>) {
        WindowsWfpConditions.validateWarpTelegramFlowForTest(
            flow = flow,
            plannedInterfaces = plannedInterfaces,
            interfaceName = WARP_INTERFACE,
            localAddresses = setOf(flow.localAddress),
        )
    }

    private fun flow() = WindowsEgressGuard.WarpTelegramFlow(
        interfaceName = WARP_INTERFACE,
        interfaceIndex = 12,
        localAddress = "10.23.45.67",
        localPort = 52_144,
        remoteAddress = TELEGRAM_ENDPOINT,
    )

    private fun assertAddressCondition(
        filter: WindowsEgressGuard.FilterSpec,
        field: String,
        expectedAddress: String,
    ) {
        val address = filter.conditions.single { it.fieldKey.toString() == field }
            .retained.single() as WindowsWfpNative.V4AddressMask
        val expectedBytes = InetAddress.getByName(expectedAddress).address
        assertEquals(ByteBuffer.wrap(expectedBytes).int, address.address)
        assertEquals(-1, address.mask)
    }

    private companion object {
        const val WARP_INTERFACE = "ozeroW12345678"
        const val WARP_INTERFACE_LUID = 12L
        const val POLICY_TUNNEL_INTERFACE_INDEX = 7
        const val TELEGRAM_ENDPOINT = "149.154.175.50"
        const val INTERFACE_CONDITION = "4cd62a49-59c3-4969-b7f3-bda5d32890a4"
        const val LOCAL_ADDRESS_CONDITION = "d9ee00de-c1ef-4617-bfe3-ffd8f5a08957"
        const val LOCAL_PORT_CONDITION = "0c1ba1af-5765-453f-af22-a8f791ac775b"
        const val REMOTE_ADDRESS_CONDITION = "b235ae9a-1d64-49b8-a44c-5ff3d9095045"
        const val REMOTE_PORT_CONDITION = "c35a604d-d22b-4e1a-91b4-68f674ee674b"
        const val PROTOCOL_CONDITION = "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7"
    }
}
