package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkBrokerHevValidationTest {
    @Test
    fun `HEV request accepts numeric loopback and documented field boundaries`() {
        val low = request().copy(
            proxyHost = "::1",
            proxyPort = 1,
            mtu = 576,
            ipv6Address = null,
            wintunRingCapacityBytes = 131_072,
            startupGraceMillis = 0,
        )
        val high = request().copy(
            proxyHost = "127.255.255.255",
            proxyPort = 65_535,
            mtu = 9_000,
            wintunRingCapacityBytes = 67_108_864,
            startupGraceMillis = 5_000,
        )

        assertDoesNotThrow { WindowsNetworkBrokerProtocol.encode(low) }
        assertDoesNotThrow { WindowsNetworkBrokerProtocol.encode(high) }
    }

    @Test
    fun `HEV request rejects invalid endpoints bounds and tunnel plan identities`() {
        val valid = request()
        val invalidRequests = listOf(
            "proxy port below range" to valid.copy(proxyPort = 0),
            "proxy port above range" to valid.copy(proxyPort = 65_536),
            "hostname instead of numeric proxy" to valid.copy(proxyHost = "localhost"),
            "non-loopback proxy" to valid.copy(proxyHost = "192.0.2.1"),
            "unreserved interface" to valid.copy(interfaceName = "other"),
            "MTU below range" to valid.copy(mtu = 575),
            "MTU above range" to valid.copy(mtu = 9_001),
            "IPv6 value in IPv4 field" to valid.copy(ipv4Address = "fc00::1"),
            "IPv4 value in IPv6 field" to valid.copy(ipv6Address = "198.18.0.2"),
            "ring below range" to valid.copy(wintunRingCapacityBytes = 131_071),
            "ring not power of two" to valid.copy(wintunRingCapacityBytes = 131_073),
            "ring above range" to valid.copy(wintunRingCapacityBytes = 67_108_865),
            "negative startup grace" to valid.copy(startupGraceMillis = -1),
            "startup grace above range" to valid.copy(startupGraceMillis = 5_001),
            "route plan with fwmark" to valid.copy(routePlan = valid.routePlan.copy(fwmark = 1)),
            "route plan with different interface" to valid.copy(
                routePlan = valid.routePlan.copy(interfaceName = "ozero-other"),
            ),
        )

        invalidRequests.forEach { (description, request) ->
            assertThrows(
                IllegalArgumentException::class.java,
                { WindowsNetworkBrokerProtocol.encode(request) },
                description,
            )
        }
    }

    private fun request() = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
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
    )
}
