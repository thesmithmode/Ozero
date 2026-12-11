package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsHevRequestValidationMatrixTest {
    @Test
    fun `HEV broker request validates endpoint and tunnel identity fields`() {
        val valid = request()

        listOf(
            valid.copy(proxyHost = "proxy.example"),
            valid.copy(proxyHost = "192.0.2.4"),
            valid.copy(proxyPort = 0),
            valid.copy(proxyPort = 65_536),
            valid.copy(interfaceName = "Ethernet"),
            valid.copy(interfaceName = "ozero interface"),
            valid.copy(mtu = 575),
            valid.copy(mtu = 9_001),
            valid.copy(ipv4Address = "2001:db8::1"),
            valid.copy(ipv4Address = "not-an-ip"),
            valid.copy(ipv6Address = "192.0.2.1"),
            valid.copy(ipv6Address = "not-an-ip"),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.encode(invalid)
            }
        }
    }

    @Test
    fun `HEV broker request validates ring capacity and startup grace boundaries`() {
        val valid = request()

        listOf(
            valid.copy(wintunRingCapacityBytes = 131_071),
            valid.copy(wintunRingCapacityBytes = 131_073),
            valid.copy(wintunRingCapacityBytes = 67_108_865),
            valid.copy(startupGraceMillis = -1),
            valid.copy(startupGraceMillis = 5_001),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.encode(invalid)
            }
        }
    }

    @Test
    fun `HEV route plan is bound to the same reserved interface and cannot carry Linux fwmark`() {
        val valid = request()

        val wrongInterface = valid.copy(
            routePlan = valid.routePlan.copy(interfaceName = "ozero-other"),
        )
        val linuxFwmark = valid.copy(
            routePlan = valid.routePlan.copy(fwmark = 438),
        )

        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(wrongInterface)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(linuxFwmark)
        }
    }

    private fun request() = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.fromString("00000000-0000-0000-0000-000000000001"),
        leaseId = UUID.fromString("00000000-0000-0000-0000-000000000002"),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        interfaceName = "ozero-test",
        mtu = 1500,
        ipv4Address = "198.18.0.1",
        ipv6Address = "fc00::1",
        udpMode = false,
        wintunRingCapacityBytes = 4_194_304,
        startupGraceMillis = 250,
        routePlan = RoutePlan(
            interfaceName = "ozero-test",
            mtu = 1500,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0", "::/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
    )
}
