package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test

class WindowsNetworkBrokerProtocolWireBytesTest {
    @Test
    fun `request encoding preserves fixed header and packet bytes`() {
        val requestId = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
        val leaseId = UUID.fromString("fedcba98-7654-3210-0123-456789abcdef")
        val cases = listOf(
            Triple(WindowsNetworkBrokerProtocol.Request.Stop(requestId, leaseId), "02", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.StopPacket(requestId, leaseId), "0c", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.TransferHevToGuard(requestId, leaseId), "14", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.StopHevGuard(requestId, leaseId), "15", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.PrepareClassifier(requestId, leaseId), "0e", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.ClassifierState(requestId, leaseId), "0f", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.StopClassifier(requestId, leaseId), "11", ""),
            Triple(WindowsNetworkBrokerProtocol.Request.Health(requestId, leaseId), "05", ""),
            Triple(
                WindowsNetworkBrokerProtocol.Request.StartPacket(requestId, leaseId, WindowsPacketTunnelKind.FPTN),
                "0b", "01",
            ),
            Triple(
                WindowsNetworkBrokerProtocol.Request.StartPacket(requestId, leaseId, WindowsPacketTunnelKind.URNETWORK),
                "0b", "02",
            ),
        )
        for ((request, opcode, payload) in cases) {
            val expected = (
                "4f5a4e420002" + opcode + "00112233445566778899aabbccddeeff" +
                    "fedcba98765432100123456789abcdef" + payload
                ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            assertArrayEquals(expected, WindowsNetworkBrokerProtocol.encode(request), request.toString())
        }
    }
}
