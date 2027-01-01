package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.windows.service.WindowsDirectClientFlow
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectDestination
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectIdentity

internal class WindowsDirectSocksServerLifecycleTest : WindowsDirectSocksTestSupport() {
    @Test
    fun `listener activation is single-use and shutdown is terminal`() {
        val server = server()
        val openUnexpectedly: (DirectIdentity, DirectDestination) -> WindowsDirectClientFlow = { _, _ ->
            error("This test must not establish a flow")
        }
        try {
            assertThrows(IllegalStateException::class.java) { server.activate(123, openUnexpectedly) }
            server.start()
            assertThrows(IllegalStateException::class.java) { server.start() }
            assertThrows(IllegalStateException::class.java) { server.activate(0, openUnexpectedly) }
            server.activate(123, openUnexpectedly)
            assertThrows(IllegalStateException::class.java) { server.activate(456, openUnexpectedly) }
        } finally {
            server.close()
        }
        server.close()
        assertThrows(IllegalStateException::class.java) { server.start() }
        assertThrows(IllegalStateException::class.java) { server.activate(123, openUnexpectedly) }
    }

    @Test
    fun `ordinary broker refusal closes that connection and allows a later flow`() {
        val attempts = AtomicInteger()
        val confirmed = AtomicInteger()
        val server = WindowsDirectSocksServer(
            ownsPair = { _, _, _, _ -> true },
            onConfirmedTcp = {
                confirmed.incrementAndGet()
                error("Unavailable telemetry must not fail an established stream")
            },
        )
        val endpoint = server.start()
        server.activate(123) { _, _ ->
            if (attempts.incrementAndGet() == 1) throw RouteConfigurationException("broker temporarily unavailable")
            EchoFlow()
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
                output.flush()
                assertDisconnected(input)
            }
            assertEquals(1, attempts.get())
            assertEquals(0, confirmed.get())

            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
                output.flush()
                assertReply(input)
                output.write(byteArrayOf(11))
                output.flush()
                socket.shutdownOutput()
                assertEquals(11, input.readUnsignedByte())
                assertEquals(-1, input.read())
            }
            assertEquals(2, attempts.get())
            assertEquals(1, confirmed.get())
        } finally {
            server.close()
        }
    }
}
