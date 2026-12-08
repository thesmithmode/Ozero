package ru.ozero.desktop

import java.net.Socket
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class InstalledLinuxVpnLifecycleSmokeTest {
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
    fun `controlled upstream verifies HTTP and DNS for both connection cycles`() {
        val destination = "203.0.113.7"
        val port = 18_080
        val marker = "test-marker"
        ControlledSocksUpstream(destination, port, marker, cycles = 2).use { upstream ->
            repeat(2) {
                connectToProbe(upstream.port, port).use { socket ->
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

    private fun connectToProbe(upstreamPort: Int, port: Int): Socket {
        val socket = Socket("127.0.0.1", upstreamPort).apply { soTimeout = 2_000 }
        try {
            socket.getOutputStream().write(byteArrayOf(5, 1, 0))
            assertArrayEquals(byteArrayOf(5, 0), socket.getInputStream().readNBytes(2))
            socket.getOutputStream().write(
                byteArrayOf(5, 1, 0, 1, 203.toByte(), 0, 113, 7, (port shr 8).toByte(), port.toByte()),
            )
            assertArrayEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0), socket.getInputStream().readNBytes(10))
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
