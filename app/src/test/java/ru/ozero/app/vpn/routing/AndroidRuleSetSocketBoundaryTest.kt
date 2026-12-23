package ru.ozero.app.vpn.routing

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.SocketFactory
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.VpnSocketProtectorHolder
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AndroidRuleSetSocketBoundaryTest {
    @Test
    fun `numeric connections bind locally and close protected sockets on bind failure`() {
        val factory = Class.forName("ru.ozero.app.vpn.routing.RuleSetSocketFactory")
            .getDeclaredField("INSTANCE").let {
                it.isAccessible = true
                it.get(null) as SocketFactory
            }
        val loopback = InetAddress.getLoopbackAddress()
        mockkObject(VpnSocketProtectorHolder)
        try {
            var attempted: Socket? = null
            every { VpnSocketProtectorHolder.isBound() } returns true
            every { VpnSocketProtectorHolder.protectSocket(any()) } answers {
                attempted = firstArg()
                true
            }
            verifySocketBoundaries(factory, loopback) { attempted }
        } finally {
            unmockkObject(VpnSocketProtectorHolder)
        }
    }

    private fun verifySocketBoundaries(factory: SocketFactory, loopback: InetAddress, attempted: () -> Socket?) {
        ServerSocket(0, 0, loopback).use { server ->
            server.soTimeout = 2_000
            verifyConnected(factory.createSocket(loopback, server.localPort), server)
            verifyConnected(factory.createSocket(loopback, server.localPort, loopback, 0), server)
            assertFailsWith<IOException> {
                factory.createSocket(loopback, server.localPort, loopback, server.localPort)
            }
            assertTrue(assertNotNull(attempted()).isClosed)
            assertFailsWith<IOException> {
                factory.createSocket("example.org", server.localPort, loopback, 0)
            }
        }
    }

    private fun verifyConnected(client: Socket, server: ServerSocket) {
        client.use { server.accept().use { assertFalse(client.isClosed) } }
    }
}
