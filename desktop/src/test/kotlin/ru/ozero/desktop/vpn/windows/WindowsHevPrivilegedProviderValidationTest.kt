package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint
import ru.ozero.desktop.vpn.forwarder.HevSocksUdpMode
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Request
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Response
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerTransport

class WindowsHevPrivilegedProviderValidationTest {
    private val provider = WindowsHevPrivilegedProvider()

    @Test
    fun `legacy start without broker-owned route plan is refused`() {
        assertThrows(IllegalStateException::class.java) { provider.start(validRequest()) }
    }

    @Test
    fun `provider refuses to start on non Windows hosts before contacting broker`() = withOsName("Linux") {
        assertThrows(IllegalStateException::class.java) {
            provider.start(validRequest(), validRoutePlan())
        }
    }

    @Test
    fun `provider rejects runtime identity that differs from the packaged runtime`() = withWindowsRuntime {
        val request = validRequest().copy(runtime = validRequest().runtime.copy(executableSha256 = "0".repeat(64)))

        assertThrows(IllegalArgumentException::class.java) {
            provider.start(request, validRoutePlan())
        }
    }

    @Test
    fun `route plan must match requested tunnel interface and mtu`() = withWindowsRuntime {
        val request = validRequest()
        val wrongInterface = validRoutePlan().copy(interfaceName = "ozero-other")
        val wrongMtu = validRoutePlan().copy(mtu = 1400)

        assertThrows(IllegalArgumentException::class.java) { provider.start(request, wrongInterface) }
        assertThrows(IllegalArgumentException::class.java) { provider.start(request, wrongMtu) }
    }

    @Test
    fun `validated HEV settings reach the broker and closing the handle stops the same lease`() = withWindowsRuntime {
        val sent = mutableListOf<Request>()
        val broker = WindowsNetworkBrokerClient {
            object : WindowsNetworkBrokerTransport {
                override fun exchange(request: Request): Response {
                    val bytes = WindowsNetworkBrokerProtocol.encode(request)
                    if (request !is Request.Health) sent += WindowsNetworkBrokerProtocol.decodeRequest(bytes)
                    return Response(request.requestId, ok = true)
                }
                override fun exchange(request: Request, onStage: (String) -> Unit): Response = exchange(request)
                override fun close() = Unit
            }
        }
        val subject = WindowsHevPrivilegedProvider(broker)
        val credentials = SocksCredentials("user", "fixture")
        val plan = validRoutePlan().copy(mtu = 1380)
        val request = validRequest().copy(socksCredentials = credentials)
        for (mode in HevSocksUdpMode.entries) {
            val tunnel = request.tunnel.copy(
                mtu = plan.mtu, udpMode = mode, ipv6Address = null, startupGraceMillis = 600,
            )
            subject.start(request.copy(tunnel = tunnel), plan).use { assertTrue(it.ownsRoutePlan) }
            val start = sent.filterIsInstance<Request.StartHev>().last()
            assertEquals(plan, start.routePlan)
            assertEquals(tunnel.interfaceName, start.interfaceName)
            assertEquals(tunnel.mtu, start.mtu)
            assertEquals(tunnel.ipv4Address, start.ipv4Address)
            assertEquals(tunnel.ipv6Address, start.ipv6Address)
            assertEquals(tunnel.startupGraceMillis, start.startupGraceMillis)
            assertEquals(tunnel.wintunRingCapacityBytes, start.wintunRingCapacityBytes)
            assertEquals(mode == HevSocksUdpMode.UDP, start.udpMode)
            assertEquals(credentials, start.socksCredentials)
            assertEquals(request.proxyEndpoint, SocksEndpoint(start.proxyHost, start.proxyPort))
            assertEquals(start.leaseId, sent.filterIsInstance<Request.Stop>().last().leaseId)
        }
        val starts = sent.filterIsInstance<Request.StartHev>()
        assertEquals(2, starts.size)
        assertNotEquals(starts.first().leaseId, starts.last().leaseId)
    }

    private fun validRequest(): HevPrivilegedStartRequest {
        val previous = System.getProperty("os.name")
        return try {
            System.setProperty("os.name", "Windows 11")
            HevPrivilegedStartRequest(
                runtime = HevRuntimeResolver.current(),
                proxyEndpoint = SocksEndpoint("127.0.0.1", 1080),
                tunnel = HevSocksTunnelConfig(interfaceName = "ozero-test"),
                socketMark = null,
            )
        } finally {
            restoreOsName(previous)
        }
    }

    private fun validRoutePlan() = RoutePlan(
        interfaceName = "ozero-test",
        mtu = 1500,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private fun withWindowsRuntime(block: () -> Unit) = withOsName("Windows 11", block)

    private fun withOsName(name: String, block: () -> Unit) {
        val previous = System.getProperty("os.name")
        try {
            System.setProperty("os.name", name)
            block()
        } finally {
            restoreOsName(previous)
        }
    }

    private fun restoreOsName(previous: String?) {
        if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
    }
}
