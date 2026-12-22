package ru.ozero.desktop

import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ExecutionException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class InstalledLinuxVpnLifecycleSmokeTest {
    @Test
    fun `failure marker exposes only allowlisted typed routing policy code`() {
        val failure = DesktopEngineStartOutcome.Failed(
            cleanupComplete = true,
            message = "secret exception details",
            errorCode = "ROUTING_POLICY_UNVERIFIED",
        )

        assertEquals(
            "OZERO_INSTALLED_VPN_CODE ROUTING_POLICY_UNVERIFIED",
            InstalledLinuxVpnLifecycleSmoke.typedFailureCodeMarker(failure),
        )
        assertEquals(
            "OZERO_INSTALLED_VPN_CODE STATE_UNAVAILABLE",
            InstalledLinuxVpnLifecycleSmoke.typedFailureCodeMarker(failure.copy(errorCode = "STATE_UNAVAILABLE")),
        )
        assertNull(
            InstalledLinuxVpnLifecycleSmoke.typedFailureCodeMarker(
                failure.copy(errorCode = "secret-token-value"),
            ),
        )
        assertNull(InstalledLinuxVpnLifecycleSmoke.typedFailureCodeMarker(DesktopEngineStartOutcome.Started))
    }

    @Test
    fun `installed lifecycle smoke refuses to run outside Linux before probing the helper`() {
        assumeFalse(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run()
        }

        assertTrue(failure.message.orEmpty().contains("available only on Linux"))
    }

    @Test
    fun `disconnect failure is terminal only after asynchronous cleanup completes`() {
        val pendingFailure = snapshot(DesktopVpnController.State.FAILED, operationPending = true)
        val completedFailure = snapshot(DesktopVpnController.State.FAILED, operationPending = false)
        val stopped = snapshot(DesktopVpnController.State.STOPPED, operationPending = false)

        assertFalse(InstalledLinuxVpnLifecycleSmoke.isTerminalDisconnectFailure(pendingFailure))
        assertTrue(InstalledLinuxVpnLifecycleSmoke.isTerminalDisconnectFailure(completedFailure))
        assertFalse(InstalledLinuxVpnLifecycleSmoke.isTerminalDisconnectFailure(stopped))
    }

    @Test
    fun `controlled upstream verifies IPv4 IPv6 HTTP and DNS for both connection cycles`() {
        val destination = "203.0.113.7"
        val ipv6Destination = "2001:db8::7"
        val port = 18_080
        val marker = "test-marker"
        ControlledSocksUpstream(
            destination,
            port,
            marker,
            cycles = 2,
            ipv6Destination = ipv6Destination,
        ).use { upstream ->
            repeat(2) {
                connectToProbe(upstream.port, port).use { socket ->
                    socket.getOutputStream().write(
                        "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n"
                            .toByteArray(),
                    )
                    assertTrue(socket.getInputStream().readBytes().decodeToString().endsWith(marker))
                }
                connectToProbe(upstream.port, port, InetAddress.getByName(ipv6Destination).address).use { socket ->
                    socket.getOutputStream().write(
                        "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n"
                            .toByteArray(),
                    )
                    assertTrue(socket.getInputStream().readBytes().decodeToString().endsWith(marker))
                }
                connectToProbe(upstream.port, InstalledDnsProbe.PORT).use { socket ->
                    socket.getOutputStream().write(InstalledDnsProbe.query)
                    assertArrayEquals(InstalledDnsProbe.response, socket.getInputStream().readBytes())
                }
            }
            upstream.awaitRequests()
        }
    }

    @Test
    fun `controlled upstream rejects SOCKS domain destinations`() {
        ControlledSocksUpstream(
            "203.0.113.7",
            18_080,
            "test-marker",
            cycles = 1,
            ipv6Destination = "2001:db8::7",
        ).use { upstream ->
            connectToProbe(upstream.port, 18_080, domain = "ozero.test").use { }
            assertThrows(ExecutionException::class.java) { upstream.awaitRequests() }
        }
    }

    private fun connectToProbe(
        upstreamPort: Int,
        port: Int,
        destination: ByteArray? = null,
        domain: String? = null,
    ): Socket {
        val socket = Socket("127.0.0.1", upstreamPort).apply { soTimeout = 2_000 }
        try {
            socket.getOutputStream().write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), socket.getInputStream().readNBytes(2))
            val address = destination ?: byteArrayOf(203.toByte(), 0, 113, 7)
            val host = if (domain == null) {
                byteArrayOf(if (address.size == 16) 4 else 1) + address
            } else {
                val domainBytes = domain.toByteArray()
                byteArrayOf(3, domainBytes.size.toByte()) + domainBytes
            }
            val request = byteArrayOf(5, 1, 0) + host + byteArrayOf(
                (port shr 8).toByte(),
                port.toByte(),
            )
            socket.getOutputStream().write(request)
            if (domain != null) return socket
            val response = socket.getInputStream().readNBytes(4)
            assertArrayEquals(byteArrayOf(5, 0, 0, 1), response)
            assertArrayEquals(byteArrayOf(127, 0, 0, 1, 0, 0), socket.getInputStream().readNBytes(6))
            return socket
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    private fun snapshot(
        state: DesktopVpnController.State,
        operationPending: Boolean,
    ) = SingboxDesktopConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        disconnecting = operationPending,
        errorMessage = null,
    )
}
