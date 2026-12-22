package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private data class QueryServiceConfigOffsets(
    val binaryPath: Int,
    val loadOrderGroup: Int,
    val tagId: Int,
    val dependencies: Int,
    val serviceStartName: Int,
    val displayName: Int,
    val size: Int,
)

class WindowsNetworkBrokerClientTest {
    @Test
    fun `stop rejection remains retryable over the live broker pipe`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        var stopAttempts = 0
        var closeCount = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                requests += request
                stopAttempts++
                return stopAttempts > 1
            }

            override fun close() {
                closeCount++
            }
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(WindowsNetworkBrokerClient(), pipe, UUID.randomUUID())

        val rejection = assertThrows(RouteConfigurationException::class.java) { lease.close() }
        assertTrue(rejection.cause is DefinitiveWindowsBrokerStopRejection)
        assertEquals(0, closeCount)
        assertThrows(IllegalStateException::class.java) { lease.healthCheck() }
        lease.close()
        lease.close()

        assertEquals(2, stopAttempts)
        assertEquals(1, closeCount)
        assertEquals(2, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>().size)
    }

    @Test
    fun `lost stop response remains unconfirmed until a trusted reconnect resolves it`() {
        var stopAttempts = 0
        var closeCount = 0
        var reconnectAttempts = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                if (request is WindowsNetworkBrokerProtocol.Request.Stop) stopAttempts++
                throw IOException("pipe EOF")
            }

            override fun close() {
                closeCount++
            }
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), pipe, UUID.randomUUID(),
            reconnect = {
                reconnectAttempts++
                throw IOException("broker unavailable")
            },
        )

        assertThrows(IOException::class.java) { lease.close() }
        assertThrows(IOException::class.java) { lease.close() }

        assertEquals(1, stopAttempts)
        assertEquals(1, reconnectAttempts)
        assertEquals(1, closeCount)
    }

    @Test
    fun `confirmed stop remains complete when local pipe close fails`() {
        var stopAttempts = 0
        var closeAttempts = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response = error("Stop must use the dedicated exchange")

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                stopAttempts++
                return true
            }

            override fun close() {
                closeAttempts++
                throw IOException("local handle close failed")
            }
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(WindowsNetworkBrokerClient(), pipe, UUID.randomUUID())

        lease.close()
        lease.close()

        assertEquals(1, stopAttempts)
        assertEquals(1, closeAttempts)
    }

    @Test
    fun `lost stop response is reconciled against a newly trusted broker connection`() {
        var firstStopAttempts = 0
        var retryStopAttempts = 0
        var reconnectAttempts = 0
        var closeAttempts = 0
        val stopLeaseIds = mutableListOf<UUID>()
        val originalPipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response = error("Unexpected request")

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                firstStopAttempts++
                stopLeaseIds += request.leaseId
                throw IOException("stop response lost")
            }

            override fun close() {
                closeAttempts++
            }
        }
        val reconciledPipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response = error("Unexpected request")

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                retryStopAttempts++
                stopLeaseIds += request.leaseId
                return true
            }

            override fun close() {
                closeAttempts++
            }
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), originalPipe, UUID.randomUUID(),
            reconnect = {
                reconnectAttempts++
                reconciledPipe
            },
        )

        assertThrows(IOException::class.java) { lease.close() }
        lease.close()
        lease.close()

        assertEquals(1, firstStopAttempts)
        assertEquals(1, reconnectAttempts)
        assertEquals(1, retryStopAttempts)
        assertEquals(2, closeAttempts)
        assertEquals(1, stopLeaseIds.distinct().size)
    }

    @Test
    fun `close request blocks new policy attachments while broker stop owns child cleanup`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                requests += request
                return false
            }

            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), pipe, UUID.randomUUID(), warpEgressOnly = true,
        )
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero12345", "149.154.175.50/32")),
        )
        lease.attachWarpPolicy(plan)

        assertThrows(RouteConfigurationException::class.java) { lease.close() }
        assertThrows(IllegalStateException::class.java) { lease.attachWarpPolicy(plan) }

        assertEquals(1, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>().size)
        assertEquals(1, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy>().size)
        assertEquals(0, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy>().size)
    }

    @Test
    fun `concurrent policy close cannot race broker stop or invert lifecycle locks`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        val stopStarted = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val detachStarted = CountDownLatch(1)
        val childCloseStarted = CountDownLatch(1)
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                if (request is WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy) detachStarted.countDown()
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                stopStarted.countDown()
                check(releaseStop.await(10, TimeUnit.SECONDS))
                requests += request
                return true
            }

            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), pipe, UUID.randomUUID(), warpEgressOnly = true,
        )
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero12345", "149.154.175.50/32")),
        )
        val attachment = lease.attachWarpPolicy(plan)
        val childThread = AtomicReference<Thread?>()
        val executor = Executors.newFixedThreadPool(2) { task ->
            Thread(task, "broker-lease-close-test").apply { isDaemon = true }
        }
        try {
            val stop = executor.submit { lease.close() }
            assertTrue(stopStarted.await(2, TimeUnit.SECONDS))
            val childClose = executor.submit {
                childThread.set(Thread.currentThread())
                childCloseStarted.countDown()
                attachment.close()
            }
            assertTrue(childCloseStarted.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (childThread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertEquals(Thread.State.BLOCKED, childThread.get()?.state)
            assertEquals(1L, detachStarted.count)

            releaseStop.countDown()
            stop.get(2, TimeUnit.SECONDS)
            childClose.get(2, TimeUnit.SECONDS)

            assertEquals(1, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>().size)
            assertEquals(0, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy>().size)
            assertEquals(1, detachStarted.count)
        } finally {
            releaseStop.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `stop route failure can retry only after a trusted broker reconnect`() {
        var stopAttempts = 0
        var closeCount = 0
        var reconnectAttempts = 0
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                if (request is WindowsNetworkBrokerProtocol.Request.Stop) stopAttempts++
                throw RouteConfigurationException("stop outcome is unknown")
            }

            override fun close() {
                closeCount++
            }
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), pipe, UUID.randomUUID(),
            reconnect = {
                reconnectAttempts++
                throw RouteConfigurationException("broker unavailable")
            },
        )

        assertThrows(RouteConfigurationException::class.java) { lease.close() }
        assertThrows(RouteConfigurationException::class.java) { lease.close() }

        assertEquals(1, stopAttempts)
        assertEquals(1, reconnectAttempts)
        assertEquals(1, closeCount)
    }

    @Test
    fun `SCM structures match Windows layouts and expose configured service command`() {
        val status = WindowsBrokerServiceStatus()
        assertEquals(36, status.size())
        // SERVICE_STATUS_PROCESS is nine consecutive DWORDs on both Windows ABIs.
        (0 until 9).forEach { index -> status.pointer.setInt(index * 4L, 0x501 + index) }
        status.read()
        assertEquals(0x501, status.serviceType)
        assertEquals(0x502, status.currentState)
        assertEquals(0x503, status.controlsAccepted)
        assertEquals(0x504, status.win32ExitCode)
        assertEquals(0x505, status.serviceSpecificExitCode)
        assertEquals(0x506, status.checkPoint)
        assertEquals(0x507, status.waitHint)
        assertEquals(0x508, status.processId)
        assertEquals(0x509, status.serviceFlags)

        // The Windows SDK QUERY_SERVICE_CONFIGW declaration is three DWORDs, two
        // pointer-sized fields, a DWORD tag, then three more pointer-sized fields. These
        // fixture offsets come from that declaration, not the JNA Structure under test.
        val pointerSize = Native.POINTER_SIZE
        val offsets = when (pointerSize) {
            4 -> QueryServiceConfigOffsets(12, 16, 20, 24, 28, 32, 36)
            8 -> QueryServiceConfigOffsets(16, 24, 32, 40, 48, 56, 64)
            else -> error("Unsupported native pointer size: $pointerSize")
        }
        val configMemory = Memory(offsets.size.toLong())
        val config = WindowsBrokerServiceConfig(configMemory)

        val command = "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"
        val group = "OzeroGroup"
        val dependencies = "Tcpip"
        val serviceAccount = "LocalSystem"
        val displayName = "Ozero Network Broker"
        val binaryPathMemory = wideString(command)
        val groupMemory = wideString(group)
        val dependenciesMemory = wideString(dependencies)
        val serviceAccountMemory = wideString(serviceAccount)
        val displayNameMemory = wideString(displayName)

        configMemory.setInt(0, 0x101)
        configMemory.setInt(4, 0x202)
        configMemory.setInt(8, 0x303)
        configMemory.setPointer(offsets.binaryPath.toLong(), binaryPathMemory)
        configMemory.setPointer(offsets.loadOrderGroup.toLong(), groupMemory)
        configMemory.setInt(offsets.tagId.toLong(), 0x404)
        configMemory.setPointer(offsets.dependencies.toLong(), dependenciesMemory)
        configMemory.setPointer(offsets.serviceStartName.toLong(), serviceAccountMemory)
        configMemory.setPointer(offsets.displayName.toLong(), displayNameMemory)
        config.read()

        assertEquals(offsets.size, config.size())
        assertEquals(0x101, config.serviceType)
        assertEquals(0x202, config.startType)
        assertEquals(0x303, config.errorControl)
        assertEquals(command, config.binaryPath?.getWideString(0))
        assertEquals(group, config.loadOrderGroup?.getWideString(0))
        assertEquals(0x404, config.tagId)
        assertEquals(dependencies, config.dependencies?.getWideString(0))
        assertEquals(serviceAccount, config.serviceStartName?.getWideString(0))
        assertEquals(displayName, config.displayName?.getWideString(0))
    }

    private fun wideString(value: String): Memory = Memory((value.length + 1L) * Native.WCHAR_SIZE).also {
        it.setWideString(0, value)
    }

    @Test
    fun `service identity requires the pipe pid to match the running SCM service and exact installed command`() {
        val expected = "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"

        assertTrue(WindowsNetworkBrokerClient.isTrustedServiceIdentity(456, 456, 4, expected, expected))
        assertFalse(WindowsNetworkBrokerClient.isTrustedServiceIdentity(456, 457, 4, expected, expected))
        assertFalse(WindowsNetworkBrokerClient.isTrustedServiceIdentity(456, 456, 1, expected, expected))
        assertFalse(
            WindowsNetworkBrokerClient.isTrustedServiceIdentity(
                456,
                456,
                4,
                "\"C:\\Temp\\Ozero.exe\" --windows-network-service",
                expected,
            ),
        )
        assertFalse(
            WindowsNetworkBrokerClient.isTrustedServiceIdentity(
                456,
                456,
                4,
                "\"C:\\Program Files\\Ozero\\Ozero.exe\" --unexpected",
                expected,
            ),
        )
    }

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

    @Test
    fun `rejected policy attachment leaves lease available for a later attach and detach`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        var rejectFirstAttachment = true
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                if (request is WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy && rejectFirstAttachment) {
                    rejectFirstAttachment = false
                    throw RouteConfigurationException("policy route installation was rejected")
                }
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                requests += request
                return true
            }

            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), pipe, UUID.randomUUID(), warpEgressOnly = true,
        )

        assertThrows(RouteConfigurationException::class.java) { lease.attachWarpPolicy(policyPlan()) }
        val firstAttachment = lease.attachWarpPolicy(policyPlan())
        firstAttachment.close()
        val secondAttachment = lease.attachWarpPolicy(policyPlan())
        secondAttachment.close()
        lease.close()

        val attachments = requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy>()
        val detachments = requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy>()
        assertEquals(3, attachments.size)
        assertEquals(2, detachments.size)
        assertEquals(attachments[1].attachmentId, detachments[0].attachmentId)
        assertEquals(attachments[2].attachmentId, detachments[1].attachmentId)
    }

    @Test
    fun `confirmed parent stop marks attached policy released without a second detach request`() {
        val requests = mutableListOf<WindowsNetworkBrokerProtocol.Request>()
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                requests += request
                return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
            }

            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean {
                requests += request
                return true
            }

            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), pipe, UUID.randomUUID(), warpEgressOnly = true,
        )
        val attachment = lease.attachWarpPolicy(policyPlan())

        lease.close()
        attachment.close()
        lease.close()

        assertEquals(1, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy>().size)
        assertEquals(0, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy>().size)
        assertEquals(1, requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>().size)
    }

    private fun policyPlan() = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
        bypassRoutes = listOf("198.51.100.8/32"),
        warpTelegramRoutes = listOf(WarpTelegramRoute("ozero12345", "149.154.175.50/32")),
    )
}
