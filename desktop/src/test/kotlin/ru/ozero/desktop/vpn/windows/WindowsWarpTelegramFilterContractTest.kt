package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpTelegramFilterContractTest {
    @Test
    fun `WARP bridge permit cannot override unleased endpoint deny`() {
        val endpoint = WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", 12)
        val filters = WindowsEgressGuard.buildFiltersForTest(
            tunnelInterfaceIndex = 7,
            permittedEgressInterfaceIndices = listOf(12),
            bypassEndpoints = emptyList(),
            protectedNetworks = emptyList(),
            warpTelegramEndpoints = listOf(endpoint),
            interfaceLuidResolver = { it.toLong() },
        )
        val bridgePermit = filters.single { it.label == "permit bridge egress interface 12 IPv4" }
        val endpointDeny = filters.single { it.label == "block unleased Telegram TCP on WARP interface 12" }
        val flowPermit = WindowsEgressGuard.buildWarpTelegramFlowPermit(
            WindowsEgressGuard.WarpTelegramFlow(
                interfaceIndex = 12,
                localAddress = "10.20.30.2",
                localPort = 52_144,
                remoteAddress = endpoint.address,
            ),
            interfaceLuidResolver = { it.toLong() },
        )
        val flowIpPermit = WindowsEgressGuard.buildWarpTelegramFlowIpPermitForTest(
            WindowsEgressGuard.WarpTelegramFlow(
                interfaceIndex = 12,
                localAddress = "10.20.30.2",
                localPort = 52_144,
                remoteAddress = endpoint.address,
            ),
            interfaceLuid = 12L,
        )

        assertEquals("78f469e2-e566-42ee-9f1a-6bc72d5d09bb", WindowsEgressGuard.SUBLAYER_KEY)
        assertEquals(0xFFFF, WindowsEgressGuard.SUBLAYER_WEIGHT)
        assertEquals(WindowsEgressGuard.SUBLAYER_KEY, endpointDeny.subLayerKey.toString())
        assertEquals(WindowsEgressGuard.SUBLAYER_KEY, flowPermit.subLayerKey.toString())
        assertEquals(WindowsEgressGuard.SUBLAYER_KEY, flowIpPermit.subLayerKey.toString())
        assertEquals(0x1002, bridgePermit.action)
        assertEquals(0xFF, bridgePermit.weight)
        assertEquals(1, bridgePermit.flags)
        assertEquals("1e5c9fae-8a84-4135-a331-950b54229ecd", bridgePermit.layer.toString())
        assertNotEquals(bridgePermit.layer.toString(), endpointDeny.layer.toString())
        assertEquals(0x1001, endpointDeny.action)
        assertEquals(1, endpointDeny.weight)
        assertEquals(9, endpointDeny.flags)
        assertEquals("09e61aea-d214-46e2-9b21-b26b0b2f28d2", endpointDeny.layer.toString())
        assertEquals(3, endpointDeny.conditions.size)
        assertTrue(endpointDeny.conditions.none {
            it.fieldKey.toString() == "c35a604d-d22b-4e1a-91b4-68f674ee674b"
        })
        assertEquals(0x1002, flowPermit.action)
        assertEquals(0xFF, flowPermit.weight)
        assertEquals(8, flowPermit.flags)
        assertEquals(endpointDeny.layer.toString(), flowPermit.layer.toString())
        assertEquals("1e5c9fae-8a84-4135-a331-950b54229ecd", flowIpPermit.layer.toString())
        assertEquals(0x1002, flowIpPermit.action)
        assertEquals(0xFF, flowIpPermit.weight)
        assertEquals(0, flowIpPermit.flags)
        assertEquals(
            setOf(
                "4cd62a49-59c3-4969-b7f3-bda5d32890a4",
                "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
            ),
            flowIpPermit.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertEquals(
            setOf(
                "4cd62a49-59c3-4969-b7f3-bda5d32890a4",
                "d9ee00de-c1ef-4617-bfe3-ffd8f5a08957",
                "0c1ba1af-5765-453f-af22-a8f791ac775b",
                "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                "c35a604d-d22b-4e1a-91b4-68f674ee674b",
                "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
            ),
            flowPermit.conditions.map { it.fieldKey.toString() }.toSet(),
        )
        assertEquals(6, flowPermit.conditions.size)
        assertEquals(443, flowPermit.conditions.single {
            it.fieldKey.toString() == "c35a604d-d22b-4e1a-91b4-68f674ee674b"
        }.value.uint16.toInt() and 0xFFFF)
        assertEquals(6, flowPermit.conditions.single {
            it.fieldKey.toString() == "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7"
        }.value.uint8.toInt() and 0xFF)
        assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.validateWarpTelegramFlowForTest(
                WindowsEgressGuard.WarpTelegramFlow(12, "10.20.30.2", 52_144, "1.1.1.1"),
                mapOf(endpoint.address to 12),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.validateWarpTelegramFlowForTest(
                WindowsEgressGuard.WarpTelegramFlow(12, "10.20.30.2", 52_144, endpoint.address, remotePort = 80),
                mapOf(endpoint.address to 12),
            )
        }
    }

    @Test
    fun `route plan accepts only Telegram IPv4 host routes`() {
        val valid = ru.ozero.desktop.vpn.routing.RoutePlan(
            interfaceName = "ozero-sbox",
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
            bypassRoutes = listOf("1.1.1.1/32"),
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute("ozeroW12345678", "149.154.175.50/32"),
            ),
        )
        assertEquals(1, valid.warpTelegramRoutes.size)
        listOf("149.154.175.50/24", "2606:4700::/128", "1.1.1.1/32").forEach { prefix ->
            assertThrows(IllegalArgumentException::class.java) {
                valid.copy(warpTelegramRoutes = listOf(
                    ru.ozero.desktop.vpn.routing.WarpTelegramRoute("ozeroW12345678", prefix),
                ))
            }
        }
    }
}
