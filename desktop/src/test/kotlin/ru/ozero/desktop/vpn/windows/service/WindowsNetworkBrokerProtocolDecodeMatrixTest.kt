package ru.ozero.desktop.vpn.windows.service

import java.io.EOFException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class WindowsNetworkBrokerProtocolDecodeMatrixTest {
    @Test
    fun `direct requests reject each invalid identity and port boundary`() {
        val valid = WindowsNetworkBrokerProtocol.Request.StartDirect(
            ID, LEASE, ATTACHMENT, FLOW,
            WindowsNetworkBrokerProtocol.DirectIdentity(10001, 10002, 10003),
            WindowsNetworkBrokerProtocol.DirectDestination("8.8.8.8", 53, WindowsDirectTransport.UDP),
        )
        val bad = mutableListOf(
            valid.copy(classifierId = LEASE),
            valid.copy(flowId = ATTACHMENT),
            valid.copy(destination = valid.destination.copy(transport = WindowsDirectTransport.TCP)),
        )
        for (port in listOf(0, 65_536)) {
            bad += valid.copy(identity = valid.identity.copy(uiPort = port))
            bad += valid.copy(identity = valid.identity.copy(classifierPort = port))
            bad += valid.copy(identity = valid.identity.copy(classifierUdpPort = port))
            bad += valid.copy(destination = valid.destination.copy(port = port))
        }
        bad.forEach { request ->
            assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.encode(request) }
        }
        assertEquals(valid, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(valid)))
    }

    @Test
    fun `direct requests reject hostname missing UDP identity and reused lease identifiers`() {
        val request = WindowsNetworkBrokerProtocol.Request.StartDirect(
            ID, LEASE, ATTACHMENT, FLOW,
            WindowsNetworkBrokerProtocol.DirectIdentity(10001, 10002, 10003),
            WindowsNetworkBrokerProtocol.DirectDestination("8.8.8.8", 53, WindowsDirectTransport.UDP),
        )
        for (bad in listOf(
            request.copy(destination = request.destination.copy(address = "example.invalid")),
            request.copy(identity = request.identity.copy(classifierUdpPort = null)),
            request.copy(flowId = LEASE),
        )) {
            assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.encode(bad) }
        }
    }

    @Test
    fun `classifier registration rejects zero pid and trailing bytes`() {
        val request = WindowsNetworkBrokerProtocol.Request.RegisterClassifier(ID, LEASE, 123)
        val encoded = WindowsNetworkBrokerProtocol.encode(request)
        val invalid = encoded.copyOf().apply {
            fill(0, size - 4, size)
        }
        assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.decodeRequest(invalid) }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(request.copy(processId = 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.decodeRequest(encoded + byteArrayOf(0))
        }
    }

    @Test
    fun `every typed request variant round trips through the binary contract`() {
        val requests = listOf(
            WindowsNetworkBrokerProtocol.Request.Start(ID, LEASE, plan()),
            WindowsNetworkBrokerProtocol.Request.Stop(ID, LEASE),
            WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
                ID, LEASE, FLOW, "ozero-warp", 12, "10.20.30.40", 50_123, "149.154.175.50",
            ),
            WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow(ID, LEASE, FLOW),
            WindowsNetworkBrokerProtocol.Request.Health(ID, LEASE),
            WindowsNetworkBrokerProtocol.Request.VerifyLease(ID, LEASE, WindowsVerifiedLeaseKind.WARP),
            WindowsNetworkBrokerProtocol.Request.VerifyLease(ID, LEASE, WindowsVerifiedLeaseKind.HEV),
            WindowsNetworkBrokerProtocol.Request.PrepareClassifier(ID, LEASE),
            WindowsNetworkBrokerProtocol.Request.ClassifierState(ID, LEASE),
            WindowsNetworkBrokerProtocol.Request.RegisterClassifier(ID, LEASE, 123),
            WindowsNetworkBrokerProtocol.Request.StopClassifier(ID, LEASE),
            WindowsNetworkBrokerProtocol.Request.StartDirect(
                ID, LEASE, ATTACHMENT, FLOW,
                WindowsNetworkBrokerProtocol.DirectIdentity(10001, 10002, null),
                WindowsNetworkBrokerProtocol.DirectDestination("8.8.8.8", 443, WindowsDirectTransport.TCP),
            ),
            WindowsNetworkBrokerProtocol.Request.StartDirect(
                ID, LEASE, ATTACHMENT, FLOW,
                WindowsNetworkBrokerProtocol.DirectIdentity(10001, 10002, 10003),
                WindowsNetworkBrokerProtocol.DirectDestination("8.8.8.8", 53, WindowsDirectTransport.UDP),
            ),
            WindowsNetworkBrokerProtocol.Request.StopDirect(ID, LEASE, FLOW),
            WindowsNetworkBrokerProtocol.Request.StartWarp(ID, LEASE, "typed-profile", false, false),
            WindowsNetworkBrokerProtocol.Request.StartHev(
                requestId = ID,
                leaseId = LEASE,
                proxyHost = "::1",
                proxyPort = 65_535,
                socksCredentials = SocksCredentials("edge-user", "edge-password"),
                interfaceName = "ozero",
                mtu = 9000,
                ipv4Address = "198.18.0.1",
                ipv6Address = null,
                udpMode = false,
                wintunRingCapacityBytes = 67_108_864,
                startupGraceMillis = 5000,
                routePlan = plan("ozero"),
            ),
            WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy(ID, LEASE, ATTACHMENT, warpPlan()),
            WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy(ID, LEASE, ATTACHMENT),
        )

        requests.forEach { request ->
            val decoded = WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request))
            assertEquals(request, decoded)
        }
    }

    @Test
    fun `every incomplete request and response prefix fails before returning a partial message`() {
        val request = WindowsNetworkBrokerProtocol.encode(WindowsNetworkBrokerProtocol.Request.Stop(ID, LEASE))
        val response = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Response(ID, ok = true, tunnelInterfaceName = "ozero123456789"),
        )

        for (length in 0 until request.size) {
            assertThrows(
                EOFException::class.java,
                { WindowsNetworkBrokerProtocol.decodeRequest(request.copyOf(length)) },
                "request prefix length $length",
            )
        }
        for (length in 0 until response.size) {
            assertThrows(
                EOFException::class.java,
                { WindowsNetworkBrokerProtocol.decodeResponse(response.copyOf(length)) },
                "response prefix length $length",
            )
        }
    }

    @Test
    fun `decoder rejects each invalid response status and identity combination`() {
        val invalidResponses = listOf(
            WindowsNetworkBrokerProtocol.Response(ID, ok = true, errorCode = -1),
            WindowsNetworkBrokerProtocol.Response(ID, ok = true, errorCode = 256),
            WindowsNetworkBrokerProtocol.Response(ID, ok = false, errorCode = 0),
            WindowsNetworkBrokerProtocol.Response(ID, ok = false, errorCode = 1, tunnelInterfaceName = "ozero"),
            WindowsNetworkBrokerProtocol.Response(ID, ok = false, errorCode = 1, processExitCode = 0),
            WindowsNetworkBrokerProtocol.Response(ID, ok = true, tunnelInterfaceName = "Ethernet"),
        )

        invalidResponses.forEach { response ->
            assertThrows(
                IllegalArgumentException::class.java,
                { WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.encode(response)) },
                response.toString(),
            )
        }
    }

    @Test
    fun `request decoder rejects bad protocol signature version and operation`() {
        val frame = WindowsNetworkBrokerProtocol.encode(WindowsNetworkBrokerProtocol.Request.Health(ID, LEASE))
        val invalidHeaders = listOf(
            frame.clone().also { it[0] = 0 },
            frame.clone().also { it[5] = 3 },
            frame.clone().also { it[6] = 0 },
        )

        invalidHeaders.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.decodeRequest(invalid)
            }
        }
    }

    private fun plan(interfaceName: String = "ozero-policy") = RoutePlan(
        interfaceName = interfaceName,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private fun warpPlan() = plan().copy(
        warpTelegramRoutes = listOf(WarpTelegramRoute("ozero-warp", "149.154.175.50/32")),
    )

    private companion object {
        val ID = UUID.fromString("00000000-0000-0000-0000-000000000101")
        val LEASE = UUID.fromString("00000000-0000-0000-0000-000000000102")
        val FLOW = UUID.fromString("00000000-0000-0000-0000-000000000103")
        val ATTACHMENT = UUID.fromString("00000000-0000-0000-0000-000000000104")
    }
}
