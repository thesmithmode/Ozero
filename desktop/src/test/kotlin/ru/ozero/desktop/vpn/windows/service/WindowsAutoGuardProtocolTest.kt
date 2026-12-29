package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsAutoGuardProtocolTest {
    private val requestId = UUID.randomUUID()
    private val leaseId = UUID.randomUUID()
    private val guardToken = UUID.randomUUID()

    private fun start(token: UUID?) = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = requestId,
        leaseId = leaseId,
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        interfaceName = "ozero",
        mtu = 1500,
        ipv4Address = "198.18.0.1",
        ipv6Address = null,
        udpMode = true,
        wintunRingCapacityBytes = 4_194_304,
        startupGraceMillis = 250,
        routePlan = RoutePlan(
            interfaceName = "ozero",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
        guardToken = token,
        autoProtected = token != null,
    )

    @Test
    fun `HEV start preserves optional guard and rejects same identity`() {
        listOf(start(null), start(null).copy(autoProtected = true), start(guardToken)).forEach { request ->
            assertEquals(
                request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.encode(start(leaseId)) }
    }

    @Test
    fun `transfer and explicit stop preserve the owner's lease identity`() {
        val requests = listOf(
            WindowsNetworkBrokerProtocol.Request.TransferHevToGuard(requestId, leaseId),
            WindowsNetworkBrokerProtocol.Request.StopHevGuard(requestId, guardToken),
        )
        requests.forEach { request ->
            assertEquals(
                request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)),
            )
        }
    }
}
