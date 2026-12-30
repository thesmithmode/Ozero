package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsDirectFlowFilterTest {
    @Test
    fun `direct TCP and UDP permits contain the exact interface and five tuple`() {
        for ((protocol, port) in listOf(6 to 8443, 17 to 53)) {
            val flow = flow(protocol = protocol, remotePort = port)
            val filter = WindowsWfpConditions.buildDirectFlowPermit(7, flow, interfaceLuid = 1234)
            assertEquals(0x1002, filter.action)
            assertEquals(8, filter.flags)
            assertEquals(6, filter.conditions.size)
            assertEquals(
                setOf(
                    "4cd62a49-59c3-4969-b7f3-bda5d32890a4", "d9ee00de-c1ef-4617-bfe3-ffd8f5a08957",
                    "0c1ba1af-5765-453f-af22-a8f791ac775b", "b235ae9a-1d64-49b8-a44c-5ff3d9095045",
                    "c35a604d-d22b-4e1a-91b4-68f674ee674b", "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7",
                ),
                filter.conditions.map { it.fieldKey.toString() }.toSet(),
            )
            assertEquals(
                1234L,
                filter.conditions.single {
                    it.fieldKey.toString() == "4cd62a49-59c3-4969-b7f3-bda5d32890a4"
                }.value.pointer!!.getLong(0),
            )
            assertEquals(
                50_000,
                filter.conditions.single {
                    it.fieldKey.toString() == "0c1ba1af-5765-453f-af22-a8f791ac775b"
                }.value.uint16.toInt() and 0xffff,
            )
            assertEquals(
                port,
                filter.conditions.single {
                    it.fieldKey.toString() == "c35a604d-d22b-4e1a-91b4-68f674ee674b"
                }.value.uint16.toInt() and 0xffff,
            )
            assertEquals(
                protocol,
                filter.conditions.single {
                    it.fieldKey.toString() == "3971ef2b-623e-4f9a-8cb1-6e79b806b9a7"
                }.value.uint8.toInt() and 0xff,
            )
        }
    }

    @Test
    fun `invalid tuples cannot create a direct permit`() {
        for (candidate in listOf(
            flow(interfaceIndex = 7), flow(protocol = 1), flow(localPort = 0), flow(remotePort = 0),
            flow(localAddress = "127.0.0.1"), flow(remoteAddress = "192.0.2.1"),
            flow(remoteAddress = "10.1.2.3"), flow(remoteAddress = "2606:4700:4700::1111"),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                WindowsWfpConditions.buildDirectFlowPermit(7, candidate, interfaceLuid = 1234)
            }
        }
    }

    @Test
    fun `IPv6 direct permits are scoped to the physical interface and exact tuple`() {
        val filter = WindowsWfpConditions.buildDirectFlowPermit(
            7,
            flow(localAddress = "2606:4700:4700::1001", remoteAddress = "2606:4700:4700::1111", protocol = 17),
            interfaceLuid = 1234,
        )
        assertEquals("e1735bde-013f-4655-b351-a49e15762df0", filter.layer.toString())
        assertEquals(6, filter.conditions.size)
        assertEquals(
            1234L,
            filter.conditions.single {
                it.fieldKey.toString() == "4cd62a49-59c3-4969-b7f3-bda5d32890a4"
            }.value.pointer!!.getLong(0),
        )
        assertThrows(IllegalArgumentException::class.java) {
            WindowsWfpConditions.buildDirectFlowPermit(
                7, flow(localAddress = "2606:4700:4700::1001", remoteAddress = "2001:db8::1"), 1234,
            )
        }
    }

    private fun flow(
        interfaceIndex: Int = 3,
        localAddress: String = "192.168.1.10",
        localPort: Int = 50_000,
        remoteAddress: String = "8.8.8.8",
        remotePort: Int = 443,
        protocol: Int = 6,
    ) = WindowsEgressGuard.DirectFlow(interfaceIndex, localAddress, localPort, remoteAddress, remotePort, protocol)
}
