package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class WindowsNetworkBrokerClientActivationMatrixTest {
    @Test
    fun `route activation starts and closes one broker lease`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { stages ->
            stages("wait-pipe-entered")
            pipe
        }

        val lease = client.activate(plan())
        lease.close()

        assertEquals(listOf("Start", "Stop"), pipe.requests.map { it::class.simpleName })
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `route activation rejects Linux marked and untyped WARP plans before opening pipe`() {
        val client = WindowsNetworkBrokerClient { error("Pipe must not open") }
        val marked = plan().copy(fwmark = 4)
        assertThrows(IllegalArgumentException::class.java) { client.activate(marked) }

        val warp = plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32")))
        assertThrows(IllegalArgumentException::class.java) { client.activate(warp) }
    }

    @Test
    fun `route activation closes pipe and wraps protocol failure`() {
        val pipe = RecordingTransport(failure = IOException("service rejected start"))
        val client = WindowsNetworkBrokerClient { pipe }

        val failure = assertThrows(RouteConfigurationException::class.java) { client.activate(plan()) }

        assertEquals("Windows network service could not activate the route lease", failure.message)
        assertTrue(failure.cause is IOException)
        assertEquals(listOf("Start"), pipe.requests.map { it::class.simpleName })
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `active lease only accepts typed WARP policy attachment`() {
        val pipe = RecordingTransport()
        var opens = 0
        val client = WindowsNetworkBrokerClient { opens++; pipe }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)

        assertThrows(IllegalArgumentException::class.java) { client.activate(plan()) }
        val attached = client.activate(
            plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32"))),
        )
        attached.close()
        session.close()

        assertEquals(1, opens)
        assertEquals(
            listOf("StartWarp", "AttachWarpPolicy", "DetachWarpPolicy", "Stop"),
            pipe.requests.map { it::class.simpleName },
        )
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `WARP start wraps request failure and closes pipe`() {
        val pipe = RecordingTransport(failure = IOException("start response lost"))
        val client = WindowsNetworkBrokerClient { pipe }

        val failure = assertThrows(RouteConfigurationException::class.java) {
            client.startWarpSession("[Interface]", bypassLan = true, egressOnly = false)
        }

        assertEquals("Windows network service could not start the WARP tunnel", failure.message)
        assertTrue(failure.cause is IOException)
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `WARP route lease accepts a typed policy attachment and detaches it before stop`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        val attached = client.activate(
            plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32"))),
        )

        attached.close()
        session.close()

        assertEquals(
            listOf("StartWarp", "AttachWarpPolicy", "DetachWarpPolicy", "Stop"),
            pipe.requests.map { it::class.simpleName },
        )
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `WARP start closes pipe when service omits tunnel identity`() {
        val pipe = RecordingTransport(tunnelInterfaceName = null)
        val client = WindowsNetworkBrokerClient { pipe }

        val failure = assertThrows(RouteConfigurationException::class.java) {
            client.startWarpSession("[Interface]", bypassLan = true, egressOnly = false)
        }

        assertEquals("Windows network service could not start the WARP tunnel", failure.message)
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `health check opens and closes a transient pipe on both success and failure`() {
        val stages = mutableListOf<String>()
        val success = RecordingTransport()
        val client = WindowsNetworkBrokerClient { onStage ->
            onStage("service-identity-check-entered")
            onStage("service-identity-scm-status succeeded=false win32Error=5")
            success
        }
        client.healthCheck(UUID.randomUUID(), stages::add)
        assertEquals(1, success.closeCalls)
        assertTrue("broker-service-identity-check-started" in stages)
        assertTrue("broker-scm-service-status-failed-win32-5" in stages)
        assertTrue("pipe-closed" in stages)

        val failedPipe = RecordingTransport(failure = IOException("unavailable"))
        val failedClient = WindowsNetworkBrokerClient { failedPipe }
        assertThrows(IOException::class.java) { failedClient.healthCheck() }
        assertEquals(1, failedPipe.closeCalls)
    }

    @Test
    fun `health check uses active lease and reports exchange failure`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        client.healthCheck(UUID.randomUUID()) {}
        session.close()

        assertEquals(listOf("StartWarp", "Health", "Stop"), pipe.requests.map { it::class.simpleName })
        assertEquals(1, pipe.closeCalls)

        val failing = RecordingTransport()
        val failingClient = WindowsNetworkBrokerClient { failing }
        val failingSession = failingClient.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        failing.failure = IOException("status unavailable")
        val stages = mutableListOf<String>()
        assertThrows(IOException::class.java) { failingClient.healthCheck(UUID.randomUUID(), stages::add) }
        failingSession.close()

        assertTrue("active-lease-health-entered" in stages)
        assertTrue("active-lease-health-failed" in stages)
        assertEquals(1, failing.closeCalls)
    }

    @Test
    fun `HEV start owns a service lease and health failure is observable`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val handle = client.startHevSession(hevRequest())

        assertTrue(handle.ownsRoutePlan)
        assertTrue(handle.isAlive())
        handle.close()

        assertTrue(pipe.requests.any { it is WindowsNetworkBrokerProtocol.Request.StartHev })
        assertTrue(pipe.requests.any { it is WindowsNetworkBrokerProtocol.Request.Stop })
        assertEquals(1, pipe.closeCalls)

        val failedPipe = RecordingTransport(failure = IOException("request failed"))
        val failedClient = WindowsNetworkBrokerClient { failedPipe }
        val failure = assertThrows(RouteConfigurationException::class.java) {
            failedClient.startHevSession(hevRequest())
        }
        assertEquals("Windows network service could not start HEV", failure.message)
        assertEquals(1, failedPipe.closeCalls)
    }

    private fun plan() = RoutePlan(
        interfaceName = "ozero-policy",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private fun hevRequest() = WindowsNetworkBrokerProtocol.Request.StartHev(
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
        routePlan = plan().copy(interfaceName = "ozero"),
    )

    private class RecordingTransport(
        private val tunnelInterfaceName: String? = "OzeroWarp1",
        var failure: IOException? = null,
    ) : WindowsNetworkBrokerTransport {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        var closeCalls = 0
            private set

        override fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
        ): WindowsNetworkBrokerProtocol.Response = exchange(request) {}

        override fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
        ): WindowsNetworkBrokerProtocol.Response {
            requests += request
            onStage("request-write-complete")
            failure?.let { throw it }
            return WindowsNetworkBrokerProtocol.Response(
                requestId = request.requestId,
                ok = true,
                tunnelInterfaceName = tunnelInterfaceName,
            )
        }

        override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
            requests += request
            return true
        }

        override fun close() {
            closeCalls++
        }
    }
}
