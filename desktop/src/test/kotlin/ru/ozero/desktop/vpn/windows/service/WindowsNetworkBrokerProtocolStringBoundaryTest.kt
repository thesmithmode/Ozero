package ru.ozero.desktop.vpn.windows.service

import java.nio.charset.CharacterCodingException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsNetworkBrokerProtocolStringBoundaryTest {
    @Test
    fun `request decoder rejects malformed UTF8 in a typed flow address field`() {
        val request = WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
            requestId = ID,
            leaseId = LEASE_ID,
            flowId = FLOW_ID,
            interfaceName = "x",
            interfaceIndex = 12,
            localAddress = "10.20.30.40",
            localPort = 50_123,
            remoteAddress = "149.154.175.50",
        )
        val frame = WindowsNetworkBrokerProtocol.encode(request).also { it[57] = 0xc3.toByte() }

        assertThrows(CharacterCodingException::class.java) {
            WindowsNetworkBrokerProtocol.decodeRequest(frame)
        }
    }

    @Test
    fun `response decoder rejects malformed UTF8 in tunnel identity`() {
        val response = WindowsNetworkBrokerProtocol.Response(ID, ok = true, tunnelInterfaceName = "x")
        val frame = WindowsNetworkBrokerProtocol.encode(response).also { it[30] = 0xff.toByte() }

        assertThrows(CharacterCodingException::class.java) {
            WindowsNetworkBrokerProtocol.decodeResponse(frame)
        }
    }

    @Test
    fun `request decoder and encoder reject embedded NUL strings`() {
        val request = WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
            requestId = ID,
            leaseId = LEASE_ID,
            flowId = FLOW_ID,
            interfaceName = "x",
            interfaceIndex = 12,
            localAddress = "10.20.30.40",
            localPort = 50_123,
            remoteAddress = "149.154.175.50",
        )
        val nulFrame = WindowsNetworkBrokerProtocol.encode(request).also { it[57] = 0 }

        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.decodeRequest(nulFrame)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(request.copy(interfaceName = "ozero\u0000pipe"))
        }
    }

    private companion object {
        val ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val LEASE_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val FLOW_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000003")
    }
}
