package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import java.util.UUID

class WindowsNetworkBrokerClientTest {
    @Test
    fun `SCM structures match Windows layouts and expose configured service command`() {
        val status = WindowsBrokerServiceStatus()
        assertEquals(36, status.size())
        val configMemory = Memory(128)
        val config = WindowsBrokerServiceConfig(configMemory)
        val commandMemory = Memory(
            ("\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service\u0000".length * Native.WCHAR_SIZE).toLong(),
        )
        val command = "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"
        commandMemory.setWideString(0, command)
        configMemory.setPointer(config.binaryPathOffset().toLong(), commandMemory)
        config.read()

        assertEquals(command, config.binaryPath?.getWideString(0))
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
}
