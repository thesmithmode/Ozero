package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.UpstreamRoute

class WindowsWarpTelegramFlowLifecycleTest {
    private val target = InetSocketAddress("149.154.175.50", 443)
    private val local = "192.0.2.2"
    private val route = UpstreamRoute(
        tunnelIfIndex = 12,
        interfaceIndex = 12,
        nextHop = "0.0.0.0",
        selectedPrefix = "149.154.175.50/32",
        hardwareInterface = false,
    )
    private val actions = mutableListOf<String>()

    @Test
    fun `exclusive bind and permit precede connect and ownership transfers only after revalidation`() {
        val connection = connector().connect(target, 1_234)
        assertSame(target, connection.target)
        assertEquals(listOf("verify", "exclusive", "bind", "permit", "connect", "verify"), actions)
        connection.close()
        connection.close()
        assertEquals(listOf("socket closed", "permit closed"), actions.drop(6))
    }

    @Test
    fun `unusable adapter addresses and stale routes fail before allocating a socket`() {
        assertThrows(IOException::class.java) {
            connector(usable = false).connect(target, 1_234)
        }
        assertEquals(emptyList<String>(), actions)
        assertThrows(IllegalArgumentException::class.java) {
            connector(selectRoute = { route.copy(interfaceIndex = 17) }).connect(target, 1_234)
        }
        assertEquals(listOf("verify"), actions)
    }

    @Test
    fun `route change during connect revokes the permit before closing the failed socket`() {
        var calls = 0
        val connector = connector(selectRoute = {
            if (++calls == 1) route else route.copy(selectedPrefix = "149.154.175.0/24")
        })
        val failure = assertThrows(IOException::class.java) { connector.connect(target, 1_234) }
        assertEquals(IllegalArgumentException::class.java, failure.cause?.javaClass)
        assertEquals(listOf("connect", "verify", "permit closed", "socket closed"), actions.takeLast(4))
    }

    @Test
    fun `permit refusal closes the bound socket without attempting a connection`() {
        val denied = IOException("service denied the flow")
        val failure = assertThrows(IOException::class.java) {
            connector(permitFailure = denied).connect(target, 1_234)
        }
        assertSame(denied, failure)
        assertEquals(listOf("verify", "exclusive", "bind", "permit", "socket closed"), actions)
    }

    @Test
    fun `connect error retains both permit and socket cleanup failures in order`() {
        val refused = IOException("connection refused")
        val failure = assertThrows(IOException::class.java) {
            connector(connectFailure = refused, failCleanup = true).connect(target, 1_234)
        }
        assertSame(refused, failure)
        assertEquals(listOf("permit cleanup", "socket cleanup"), failure.suppressed.map { it.message })
        assertEquals(listOf("connect", "permit closed", "socket closed"), actions.takeLast(3))
    }

    private fun connector(
        usable: Boolean = true,
        selectRoute: () -> UpstreamRoute = { route },
        permitFailure: IOException? = null,
        connectFailure: IOException? = null,
        failCleanup: Boolean = false,
    ): WindowsWarpTelegramSocketConnector {
        val addresses = listOf("::1", "0.0.0.0", "127.0.0.1", "169.254.1.1", "224.0.0.1") +
            if (usable) listOf(local) else emptyList()
        return WindowsWarpTelegramSocketConnector(
            interfaceName = "ozero-test",
            findAdapter = { name ->
                WindowsWarpTelegramSocketConnector.Adapter(name, 12, addresses.asSequence().map(InetAddress::getByName))
            },
            routeVerifier = {
                { name, endpoint ->
                    assertEquals("ozero-test", name)
                    assertEquals(target.address.hostAddress, endpoint)
                    actions += "verify"
                    selectRoute()
                }
            },
            createSocket = { RecordingSocket(connectFailure, failCleanup) },
            permitFlow = { flow ->
                actions += "permit"
                assertEquals(
                    WindowsEgressGuard.WarpTelegramFlow("ozero-test", 12, local, 40_123, target.address.hostAddress),
                    flow,
                )
                if (permitFailure != null) throw permitFailure
                AutoCloseable {
                    actions += "permit closed"
                    if (failCleanup) throw IOException("permit cleanup")
                }
            },
        )
    }

    private inner class RecordingSocket(
        private val connectFailure: IOException?,
        private val failCleanup: Boolean,
    ) : Socket() {
        override fun setReuseAddress(on: Boolean) {
            assertEquals(false, on)
            actions += "exclusive"
        }

        override fun bind(bindpoint: SocketAddress) {
            assertEquals(InetSocketAddress(local, 0), bindpoint)
            actions += "bind"
        }

        override fun getLocalPort(): Int = 40_123

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            assertEquals(target, endpoint)
            assertEquals(1_234, timeout)
            actions += "connect"
            if (connectFailure != null) throw connectFailure
        }

        override fun close() {
            actions += "socket closed"
            if (failCleanup) throw IOException("socket cleanup")
        }
    }
}
