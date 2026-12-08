package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsUnderlayFlowFilterTest {
    @Test
    fun `underlay permit matches one TCP socket tuple on the requested interface`() {
        val flow = flow()
        val filter = WindowsEgressGuard.buildUnderlayFlowPermit(
            tunnelInterfaceIndex = 7,
            flow = flow,
            interfaceLuid = 0x1234,
        )

        assertEquals("09e61aea-d214-46e2-9b21-b26b0b2f28c8", filter.layer.toString())
        assertEquals(0x1002, filter.action)
        assertEquals(0xFF, filter.weight, "the exact flow permit must outrank Ozero's same-sublayer block")
        assertEquals(8, filter.flags, "only the exact socket tuple may clear lower-weight block actions")
        assertEquals(
            setOf(
                "4cd62a49-59c3-4969-b7f3-bda5d32890a4",
                "d9ee00de-c1ef-4617-bfe3-ffd8f5a08957",
                "0c1ba1af-5765-453f-af22-a8f791ac775b",
                "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                "c35a604d-d22b-4e1a-91b4-68f674ee674b",
                "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
            ),
            filter.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertEquals(6, filter.conditions.size, "the permit must not degrade to a destination-wide exception")
        assertEquals(
            0x1234L,
            filter.conditions.single {
                it.fieldKey.toString() == "4cd62a49-59c3-4969-b7f3-bda5d32890a4"
            }.value.pointer!!.getLong(0L),
        )
        assertEquals(
            51_234,
            filter.conditions.single {
                it.fieldKey.toString() == "0c1ba1af-5765-453f-af22-a8f791ac775b"
            }.value.uint16.toInt() and 0xFFFF,
        )
        assertEquals(
            443,
            filter.conditions.single {
                it.fieldKey.toString() == "c35a604d-d22b-4e1a-91b4-68f674ee674b"
            }.value.uint16.toInt() and 0xFFFF,
        )
        assertEquals(
            6,
            filter.conditions.single {
                it.fieldKey.toString() == "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7"
            }.value.uint8.toInt() and 0xFF,
        )
    }

    @Test
    fun `flow validation rejects broad or unsafe underlay exceptions`() {
        val invalidFlows = listOf(
            flow(interfaceIndex = 7),
            flow(protocol = 17),
            flow(remotePort = 80),
            flow(remoteAddress = "192.0.2.10"),
            flow(remoteAddress = "10.20.30.40"),
            flow(localAddress = "127.0.0.1"),
            flow(remoteAddress = "2606:4700:4700::1111"),
            flow(remoteAddress = "2001:2::1"),
            flow(remoteAddress = "2002::1"),
            flow(remoteAddress = "3fff::1"),
        )

        invalidFlows.forEach { candidate ->
            assertThrows(IllegalArgumentException::class.java) { candidate.validate(tunnelInterfaceIndex = 7) }
        }
    }

    @Test
    fun `ordinary TCP routing remains denied at transport layer`() {
        val fullTunnelFilters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = listOf(WindowsEgressGuard.BypassEndpoint("1.1.1.1", 2, true)),
            protectedNetworks = emptyList(),
            interfaceLuidResolver = { it.toLong() },
        )
        val tcpTransportBlock = fullTunnelFilters.single {
            it.label == "block non-tunnel TCP/UDP IPv4 egress"
        }

        assertEquals(0x1001, tcpTransportBlock.action)
        assertEquals(1, tcpTransportBlock.weight)
        assertEquals(9, tcpTransportBlock.flags, "persistent full-tunnel block keeps its clear-action-right flag")
        assertTrue(
            tcpTransportBlock.conditions.any {
                it.fieldKey.toString() == "4cd62a49-59c3-4969-b7f3-bda5d32890a4"
            },
        )
        assertTrue(
            tcpTransportBlock.conditions.any {
                it.fieldKey.toString() == "632ce23b-5167-435c-86d7-e903684aa80c"
            },
        )
        assertFalse(
            tcpTransportBlock.conditions.any {
                it.fieldKey.toString() == "b235ae9a-1d64-49b8-a44c-5ff3d9095045"
            },
            "the general TCP/UDP block must cover destinations outside endpoint exceptions",
        )
    }

    @Test
    fun `WARP Telegram endpoint block has lower priority than only an exact future flow permit`() {
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            warpTelegramEndpoints = listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12)),
            interfaceLuidResolver = { it.toLong() },
        )
        val endpointBlock = filters.single { it.label == "block unleased Telegram TCP on WARP interface 12" }

        assertEquals("09e61aea-d214-46e2-9b21-b26b0b2f28c8", endpointBlock.layer.toString())
        assertEquals(0x1001, endpointBlock.action)
        assertEquals(1, endpointBlock.weight)
        assertEquals(9, endpointBlock.flags)
        assertEquals(
            setOf(
                "4cd62a49-59c3-4969-b7f3-bda5d32890a4",
                "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
            ),
            endpointBlock.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertTrue(filters.any { it.label == "block non-tunnel TCP/UDP IPv6 egress" })
        WindowsEgressGuard.validateWarpTelegramEndpointsForTest(
            7,
            listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12)),
        )
        listOf(
            listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 0)),
            listOf(
                WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12),
                WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12),
            ),
            listOf(
                WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12),
                WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.51", 13),
            ),
        ).forEach { invalidEndpoints ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsEgressGuard.validateWarpTelegramEndpointsForTest(7, invalidEndpoints)
            }
        }
    }

    @Test
    fun `WARP Telegram endpoint block has lower priority than only an exact future flow permit`() {
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            warpTelegramEndpoints = listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12)),
            interfaceLuidResolver = { it.toLong() },
        )
        val endpointBlock = filters.single { it.label == "block unleased Telegram TCP on WARP interface 12" }

        assertEquals("09e61aea-d214-46e2-9b21-b26b0b2f28c8", endpointBlock.layer.toString())
        assertEquals(0x1001, endpointBlock.action)
        assertEquals(1, endpointBlock.weight)
        assertEquals(9, endpointBlock.flags)
        assertEquals(
            setOf(
                "4cd62a49-59c3-4969-b7f3-bda5d32890a4",
                "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
            ),
            endpointBlock.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertTrue(filters.any { it.label == "block non-tunnel TCP/UDP IPv6 egress" })
    }

    @Test
    fun `WARP Telegram endpoint block has lower priority than only an exact future flow permit`() {
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = emptyList(),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            warpTelegramEndpoints = listOf(WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12)),
            interfaceLuidResolver = { it.toLong() },
        )
        val endpointBlock = filters.single { it.label == "block unleased Telegram TCP on WARP interface 12" }

        assertEquals("09e61aea-d214-46e2-9b21-b26b0b2f28c8", endpointBlock.layer.toString())
        assertEquals(0x1001, endpointBlock.action)
        assertEquals(1, endpointBlock.weight)
        assertEquals(9, endpointBlock.flags)
        assertEquals(
            setOf(
                "4cd62a49-59c3-4969-b7f3-bda5d32890a4",
                "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
            ),
            endpointBlock.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertTrue(filters.any { it.label == "block non-tunnel TCP/UDP IPv6 egress" })
    }

    private fun flow(
        interfaceIndex: Int = 2,
        localAddress: String = "192.168.10.20",
        localPort: Int = 51_234,
        remoteAddress: String = "1.1.1.1",
        remotePort: Int = 443,
        protocol: Int = 6,
    ) = WindowsEgressGuard.UnderlayFlow(
        interfaceIndex = interfaceIndex,
        localAddress = localAddress,
        localPort = localPort,
        remoteAddress = remoteAddress,
        remotePort = remotePort,
        protocol = protocol,
    )
}
