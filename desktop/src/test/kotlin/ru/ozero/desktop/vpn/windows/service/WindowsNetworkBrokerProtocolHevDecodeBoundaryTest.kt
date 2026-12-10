package ru.ozero.desktop.vpn.windows.service

import java.nio.ByteBuffer
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkBrokerProtocolHevDecodeBoundaryTest {
    @Test
    fun `HEV decoder rejects untrusted endpoint tunnel and timing fields`() {
        val valid = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Request.StartHev(
                requestId = ID,
                leaseId = LEASE_ID,
                proxyHost = "127.0.0.1",
                proxyPort = 1080,
                interfaceName = "ozero",
                mtu = 1500,
                ipv4Address = "198.18.0.1",
                ipv6Address = "fc00::1",
                udpMode = true,
                wintunRingCapacityBytes = 4_194_304,
                startupGraceMillis = 250,
                routePlan = RoutePlan(
                    interfaceName = "ozero",
                    fwmark = null,
                    tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
                    bypassRoutes = listOf("198.51.100.8/32"),
                ),
            ),
        )
        val invalidFrames = listOf(
            "non-loopback proxy" to valid.copyOf().also {
                "192.0.2.1".toByteArray().copyInto(it, 41)
            },
            "invalid proxy port" to valid.copyOf().also { ByteBuffer.wrap(it).putInt(50, 0) },
            "unreserved interface" to valid.copyOf().also {
                "badxx".toByteArray().copyInto(it, 57)
            },
            "invalid MTU" to valid.copyOf().also { ByteBuffer.wrap(it).putInt(62, 575) },
            "wrong IPv4 family" to valid.copyOf().also {
                "fc00::1   ".toByteArray().copyInto(it, 68)
            },
            "wrong IPv6 family" to valid.copyOf().also {
                "1.1.1.1".toByteArray().copyInto(it, 80)
            },
            "invalid packet ring size" to valid.copyOf().also { ByteBuffer.wrap(it).putLong(88, 131_073) },
            "excessive startup grace" to valid.copyOf().also { ByteBuffer.wrap(it).putLong(96, 5_001) },
            "route plan interface mismatch" to valid.copyOf().also {
                "other".toByteArray().copyInto(it, 106)
            },
        )

        invalidFrames.forEach { (description, frame) ->
            assertThrows(
                IllegalArgumentException::class.java,
                { WindowsNetworkBrokerProtocol.decodeRequest(frame) },
                description,
            )
        }
    }

    private companion object {
        val ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000011")
        val LEASE_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000012")
    }
}
