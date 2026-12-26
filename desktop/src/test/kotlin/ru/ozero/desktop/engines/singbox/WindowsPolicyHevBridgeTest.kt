package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider

class WindowsPolicyHevBridgeTest {
    @Test
    fun `Windows UDP table identifies the owner of a loopback datagram socket`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            assertTrue(WindowsPolicySocksSocketOwnership.ownsUdpPort(socket.localPort, ProcessHandle.current().pid()))
            assertFalse(WindowsPolicySocksSocketOwnership.ownsUdpPort(socket.localPort, 0))
        }
    }

    @Test
    fun `Windows TCP table identifies both halves of a live loopback pair`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val server = thread { listener.accept().use { it.getInputStream().read() } }
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listener.localPort))
                assertTrue(WindowsPolicySocksSocketOwnership.isOwned(socket, ProcessHandle.current().pid()))
                assertTrue(
                    WindowsPolicySocksSocketOwnership.isOwnedPair(
                        socket.localPort, ProcessHandle.current().pid(), socket.port, ProcessHandle.current().pid(),
                    ),
                )
                assertFalse(
                    WindowsPolicySocksSocketOwnership.isOwnedPair(
                        socket.localPort, ProcessHandle.current().pid(), socket.port, 0,
                    ),
                )
            }
            server.join(2_000)
            assertFalse(server.isAlive)
        }
    }

    @Test
    fun `readiness requires a successful SOCKS username password challenge`() {
        val credentials = SocksCredentials("ozero-policy", "session-secret")
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val bridge = bridge(listener.localPort, credentials)
            val server = thread {
                listener.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val output = DataOutputStream(socket.getOutputStream())
                    assertTrue(input.readUnsignedByte() == 5)
                    assertTrue(input.readUnsignedByte() == 1)
                    assertTrue(input.readUnsignedByte() == 2)
                    output.write(byteArrayOf(5, 2))
                    output.flush()
                    assertTrue(input.readUnsignedByte() == 1)
                    val username = ByteArray(input.readUnsignedByte()).also(input::readFully)
                    val password = ByteArray(input.readUnsignedByte()).also(input::readFully)
                    assertTrue(username.contentEquals(credentials.username.toByteArray()))
                    assertTrue(password.contentEquals(credentials.password.toByteArray()))
                    password.fill(0)
                    output.write(byteArrayOf(1, 0))
                    output.flush()
                }
            }

            assertTrue(bridge.isReady(1234))
            server.join(2_000)
            assertFalse(server.isAlive)
        }
    }

    @Test
    fun `unrelated loopback listener does not satisfy readiness`() {
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val bridge = bridge(
                listener.localPort,
                SocksCredentials("ozero-policy", "session-secret"),
                ownsConnectedSocket = { _, _ -> false },
            )
            val bytesRead = AtomicInteger()
            val server = thread {
                listener.accept().use { socket ->
                    socket.soTimeout = 2_000
                    try {
                        if (socket.getInputStream().read() >= 0) bytesRead.incrementAndGet()
                    } catch (_: SocketTimeoutException) {
                        // The bridge must close an unverified listener without sending credentials.
                    }
                }
            }

            assertFalse(bridge.isReady(1234))
            server.join(2_000)
            assertFalse(server.isAlive)
            assertEquals(0, bytesRead.get())
        }
    }

    private fun bridge(
        port: Int,
        credentials: SocksCredentials,
        ownsConnectedSocket: (Socket, Long) -> Boolean = { _, _ -> true },
    ) = WindowsPolicyHevBridge(
        provider = HevPrivilegedProvider { error("HEV provider must not start during readiness") },
        port = port,
        credentials = credentials,
        ownsConnectedSocket = ownsConnectedSocket,
    )
}
