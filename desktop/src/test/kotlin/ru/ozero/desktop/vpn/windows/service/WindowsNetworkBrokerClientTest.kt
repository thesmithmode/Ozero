package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import java.util.UUID

class WindowsNetworkBrokerClientTest {
    @Test
    fun `policy detach remains retryable until the service confirms release`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        var detachAttempts = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                if (request is WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy) {
                    detachAttempts++
                    if (detachAttempts == 1) error("transient service detach failure")
                }
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun close() = Unit
        }
        val client = WindowsNetworkBrokerClient()
        val leaseId = UUID.randomUUID()
        val lease = WindowsNetworkBrokerClient.BrokerLease(client, pipe, leaseId, warpEgressOnly = true)
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero12345", "149.154.175.50/32")),
        )
        val attachment = lease.attachWarpPolicy(plan)

        assertThrows(IllegalStateException::class.java) { attachment.close() }
        attachment.close()
        attachment.close()

        assertEquals(2, detachAttempts)
        val detachRequests = requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy>()
        assertEquals(2, detachRequests.size)
        assertEquals(1, detachRequests.map { it.attachmentId }.distinct().size)
    }
}
