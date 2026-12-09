package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

class WindowsNetworkBrokerClientCleanupTest {
    @Test
    fun `flow release retries same service identity after lost acknowledgement`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        var releaseAttempts = 0
        var stopAttempts = 0
        var closeAttempts = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                if (request is WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow) {
                    releaseAttempts++
                    if (releaseAttempts == 1) throw IOException("release acknowledgement was lost")
                }
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                stopAttempts++
                return true
            }

            override fun close() {
                closeAttempts++
            }
        }
        val leaseId = UUID.randomUUID()
        val lease = WindowsNetworkBrokerClient.BrokerLease(WindowsNetworkBrokerClient(), pipe, leaseId, true)
        val flow = lease.permitWarpTelegramFlow(
            WindowsEgressGuard.WarpTelegramFlow(
                interfaceName = "ozero123456789",
                interfaceIndex = 12,
                localAddress = "10.20.30.40",
                localPort = 50_123,
                remoteAddress = "149.154.175.50",
            ),
        )

        assertThrows(IOException::class.java) { flow.close() }
        flow.close()
        flow.close()
        lease.close()

        val permits = requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.PermitWarpFlow>()
        val releases = requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow>()
        assertEquals(1, permits.size)
        assertEquals(2, releases.size)
        assertEquals(1, releases.map { it.flowId }.distinct().size)
        assertEquals(leaseId, permits.single().leaseId)
        assertEquals(leaseId, releases.first().leaseId)
        assertEquals(2, releaseAttempts)
        assertEquals(1, stopAttempts)
        assertEquals(1, closeAttempts)
    }

    @Test
    fun `confirmed parent stop closes child flow handle without duplicate release`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        var stopAttempts = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                stopAttempts++
                return true
            }

            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(),
            pipe,
            UUID.randomUUID(),
            warpEgressOnly = true,
        )
        val flow = lease.permitWarpTelegramFlow(
            WindowsEgressGuard.WarpTelegramFlow(
                interfaceName = "ozero123456789",
                interfaceIndex = 12,
                localAddress = "10.20.30.40",
                localPort = 50_123,
                remoteAddress = "149.154.175.50",
            ),
        )

        lease.close()
        flow.close()
        lease.close()

        assertEquals(1, stopAttempts)
        assertEquals(1, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.PermitWarpFlow>().size)
        assertEquals(0, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow>().size)
    }
}
