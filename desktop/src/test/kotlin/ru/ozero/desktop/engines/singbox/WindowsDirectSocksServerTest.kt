package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.windows.service.WindowsDirectClientFlow
import ru.ozero.desktop.vpn.windows.service.WindowsDirectTransport
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectDestination
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectIdentity

class WindowsDirectSocksServerTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `listener is closed before activation and rejects a different classifier before negotiation`() {
        val allow = AtomicBoolean(false)
        val server = WindowsDirectSocksServer(ownsPair = { _, _, _, _ -> allow.get() }, ownsUdp = { _, _ -> true })
        val endpoint = server.start()
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 2_000
                assertEquals(-1, socket.getInputStream().read())
            }
            server.activate(123) { _, _ -> error("not reachable") }
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 2_000
                assertEquals(-1, socket.getInputStream().read())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `numeric tcp is authenticated and uses service framing with half close`() {
        val calls = CopyOnWriteArrayList<Pair<DirectIdentity, DirectDestination>>()
        val confirmed = CountDownLatch(1)
        val server = WindowsDirectSocksServer(
            ownsPair = { _, _, _, _ -> true }, ownsUdp = { _, _ -> true }, onConfirmedTcp = { confirmed.countDown() },
        )
        val endpoint = server.start()
        server.activate(123) { identity, destination ->
            calls += identity to destination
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
                assertReply(input)
                assertTrue(confirmed.await(3, TimeUnit.SECONDS))
                output.write(byteArrayOf(10, 11, 12))
                output.flush()
                socket.shutdownOutput()
                assertArrayEquals(byteArrayOf(10, 11, 12), ByteArray(3).also(input::readFully))
                assertEquals(-1, input.read())
                assertEquals(1, calls.size)
                assertEquals(WindowsDirectTransport.TCP, calls.single().second.transport)
                assertEquals("8.8.8.8", calls.single().second.address)
                assertEquals(443, calls.single().second.port)
                assertEquals(socket.localPort, calls.single().first.classifierPort)
                assertEquals(endpoint.port, calls.single().first.uiPort)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `domain requests and incorrect credentials never open a service flow`() {
        val calls = CopyOnWriteArrayList<Pair<DirectIdentity, DirectDestination>>()
        val server = server()
        val endpoint = server.start()
        server.activate(123) { identity, destination ->
            calls += identity to destination
            EchoFlow()
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                output.write(byteArrayOf(5, 1, 2))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(2, input.readUnsignedByte())
                output.write(byteArrayOf(1, 1, 120, 1, 121))
                output.flush()
                assertEquals(1, input.readUnsignedByte())
                assertEquals(1, input.readUnsignedByte())
            }
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 3, 1, 120, 1, -69))
                output.flush()
                assertDisconnected(input)
            }
            assertTrue(calls.isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun `oversized return frame aborts both directions`() {
        val server = server()
        val endpoint = server.start()
        server.activate(123) { _, _ ->
            object : WindowsDirectClientFlow {
                override val input = DataInputStream(ByteArrayInputStream(byteArrayOf(64, 1)))
                override val output = DataOutputStream(ByteArrayOutputStream())
                override fun close() = Unit
            }
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
                output.flush()
                assertReply(input)
                assertEquals(-1, input.read())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `udp rejects fragments and another owner then pins numeric destination and source port`() {
        val allowUdp = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<Pair<DirectIdentity, DirectDestination>>()
        val server = WindowsDirectSocksServer(ownsPair = { _, _, _, _ -> true }, ownsUdp = { _, _ -> allowUdp.get() })
        val endpoint = server.start()
        server.activate(123) { identity, destination ->
            calls += identity to destination
            EchoFlow(datagram = true)
        }
        try {
            Socket(loopback, endpoint.port).use { control ->
                control.soTimeout = 3_000
                val input = DataInputStream(control.getInputStream())
                val output = DataOutputStream(control.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                val udpPort = assertReply(input)
                DatagramSocket(InetSocketAddress(loopback, 0)).use { udp ->
                    checkUdpFlow(udp, InetSocketAddress(loopback, udpPort), calls, allowUdp)
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `oversized udp frame closes only its own destination`() {
        val calls = CopyOnWriteArrayList<DirectDestination>()
        val confirmed = AtomicInteger()
        val server = WindowsDirectSocksServer(
            ownsPair = { _, _, _, _ -> true },
            ownsUdp = { _, _ -> true },
            onConfirmedUdp = { confirmed.incrementAndGet() },
        )
        val endpoint = server.start()
        server.activate(123) { _, destination ->
            calls += destination
            if (destination.port == 54) {
                object : WindowsDirectClientFlow {
                    override val input = DataInputStream(ByteArrayInputStream(byteArrayOf(-1, -1)))
                    override val output = DataOutputStream(ByteArrayOutputStream())
                    override fun close() = Unit
                }
            } else {
                EchoFlow(datagram = true)
            }
        }
        try {
            Socket(loopback, endpoint.port).use { control ->
                control.soTimeout = 3_000
                val input = DataInputStream(control.getInputStream())
                val output = DataOutputStream(control.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                val target = InetSocketAddress(loopback, assertReply(input))
                DatagramSocket(InetSocketAddress(loopback, 0)).use { udp ->
                    udp.soTimeout = 3_000
                    val first = byteArrayOf(0, 0, 0, 1, 8, 8, 4, 4, 0, 54, 42)
                    val second = byteArrayOf(0, 0, 0, 1, 8, 8, 4, 4, 0, 53, 43)
                    assertEquals(0, confirmed.get())
                    udp.send(DatagramPacket(first, first.size, target))
                    repeat(2) {
                        udp.send(DatagramPacket(second, second.size, target))
                        val response = DatagramPacket(ByteArray(128), 128)
                        udp.receive(response)
                        assertArrayEquals(second, response.data.copyOf(response.length))
                    }
                    assertEquals(2, calls.size)
                }
            }
        } finally {
            server.close()
        }
        assertEquals(1, confirmed.get())
    }

    @Test
    fun `numeric ipv6 is canonicalized before reaching the broker`() {
        val calls = CopyOnWriteArrayList<Pair<DirectIdentity, DirectDestination>>()
        val server = server()
        val endpoint = server.start()
        server.activate(123) { identity, destination ->
            calls += identity to destination
            EchoFlow()
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 4))
                output.write(ByteArray(15))
                output.writeByte(1)
                output.writeShort(443)
                output.flush()
                assertReply(input)
                assertEquals("::1", calls.single().second.address)
                socket.shutdownOutput()
                assertEquals(-1, input.read())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `close cannot release the guard while an open callback is still returning a flow`() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val childClosed = CountDownLatch(1)
        val server = WindowsDirectSocksServer(
            ownsPair = { _, _, _, _ -> true },
            closeTimeoutMillis = 1_000,
        )
        val endpoint = server.start()
        server.activate(123) { _, _ ->
            entered.countDown()
            while (true) {
                try {
                    unblock.await()
                    break
                } catch (_: InterruptedException) {
                    // An in-flight broker callback may outlive worker cancellation.
                }
            }
            object : WindowsDirectClientFlow {
                override val input = DataInputStream(ByteArrayInputStream(byteArrayOf()))
                override val output = DataOutputStream(ByteArrayOutputStream())
                override fun close() {
                    childClosed.countDown()
                }
            }
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
                output.flush()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertThrows(IOException::class.java) { server.close() }
                assertEquals(1L, childClosed.count)
                unblock.countDown()
                assertTrue(childClosed.await(3, TimeUnit.SECONDS))
            }
        } finally {
            unblock.countDown()
            server.close()
        }
    }

    @Test
    fun `shutdown snapshots tolerate a resource disappearing after the size check`() {
        val disappearing = object : AbstractCollection<AutoCloseable>() {
            override val size: Int get() = 1
            override fun iterator(): Iterator<AutoCloseable> = emptyList<AutoCloseable>().iterator()
        }
        assertTrue(snapshotForClose(disappearing).isEmpty())
        assertEquals(listOf(1, 2), snapshotForClose(listOf(1, 2)))
    }

    @Test
    fun `close awaits a flow that returns while shutdown is in progress`() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val server = server()
        val endpoint = server.start()
        server.activate(123) { _, _ ->
            entered.countDown()
            try {
                allowReturn.await()
            } catch (_: InterruptedException) {
                cancelled.countDown()
                allowReturn.await()
            }
            object : WindowsDirectClientFlow {
                override val input = DataInputStream(ByteArrayInputStream(byteArrayOf()))
                override val output = DataOutputStream(ByteArrayOutputStream())
                override fun close() {
                    closing.countDown()
                    allowClose.await()
                }
            }
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
                output.flush()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                val stopped = CompletableFuture.runAsync { server.close() }
                assertTrue(cancelled.await(3, TimeUnit.SECONDS))
                allowReturn.countDown()
                assertTrue(closing.await(3, TimeUnit.SECONDS))
                assertFalse(stopped.isDone)
                allowClose.countDown()
                stopped.get(3, TimeUnit.SECONDS)
            }
        } finally {
            allowReturn.countDown()
            allowClose.countDown()
            server.close()
        }
    }

    @Test
    fun `blocked flow cleanup times out and retains the flow until retry`() {
        val closing = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val server = WindowsDirectSocksServer(
            ownsPair = { _, _, _, _ -> true },
            closeTimeoutMillis = 1_000,
        )
        val endpoint = server.start()
        server.activate(123) { _, _ ->
            object : WindowsDirectClientFlow {
                private val incoming = PipedInputStream()
                private val peer = PipedOutputStream(incoming)
                override val input = DataInputStream(incoming)
                override val output = DataOutputStream(ByteArrayOutputStream())
                override fun close() {
                    closing.countDown()
                    unblock.await()
                    peer.close()
                    incoming.close()
                }
            }
        }
        try {
            Socket(loopback, endpoint.port).use { socket ->
                socket.soTimeout = 3_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
                output.flush()
                assertReply(input)
                assertThrows(IOException::class.java) { server.close() }
                assertTrue(closing.await(3, TimeUnit.SECONDS))
                unblock.countDown()
            }
        } finally {
            unblock.countDown()
            server.close()
        }
    }

    @Test
    fun `broker failure retains cleanup for retry and never opens traffic`() {
        val requested = CountDownLatch(1)
        val mayClose = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val confirmed = AtomicBoolean(false)
        val server = WindowsDirectSocksServer(
            ownsPair = { _, _, _, _ -> true }, onConfirmedTcp = { confirmed.set(true) },
        )
        val endpoint = server.start()
        server.activate(123) { _, _ ->
            requested.countDown()
            throw RouteConfigurationException(
                "failed",
                null,
                AutoCloseable {
                    if (!mayClose.get()) throw IOException("still open")
                    closed.set(true)
                },
            )
        }
        Socket(loopback, endpoint.port).use { socket ->
            socket.soTimeout = 3_000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            authenticate(input, output, endpoint)
            output.write(byteArrayOf(5, 1, 0, 1, 8, 8, 8, 8, 1, -69))
            output.flush()
            assertTrue(requested.await(3, TimeUnit.SECONDS))
            assertEquals(-1, input.read())
        }
        assertThrows(IOException::class.java) { server.close() }
        assertFalse(closed.get())
        assertFalse(confirmed.get())
        mayClose.set(true)
        server.close()
        assertTrue(closed.get())
    }

    private fun server() =
        WindowsDirectSocksServer(ownsPair = { _, _, _, _ -> true }, ownsUdp = { _, _ -> true })

    private fun authenticate(input: DataInputStream, output: DataOutputStream, endpoint: WindowsDirectSocksEndpoint) {
        output.write(byteArrayOf(5, 1, 2))
        output.flush()
        assertEquals(5, input.readUnsignedByte())
        assertEquals(2, input.readUnsignedByte())
        val username = endpoint.credentials.username.toByteArray()
        val password = endpoint.credentials.password.toByteArray()
        output.writeByte(1)
        output.writeByte(username.size)
        output.write(username)
        output.writeByte(password.size)
        output.write(password)
        output.flush()
        assertEquals(1, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
    }

    private fun checkUdpFlow(
        udp: DatagramSocket,
        target: InetSocketAddress,
        calls: CopyOnWriteArrayList<Pair<DirectIdentity, DirectDestination>>,
        allowUdp: AtomicBoolean,
    ) {
        udp.soTimeout = 500
        val valid = byteArrayOf(0, 0, 0, 1, 8, 8, 4, 4, 0, 53, 42)
        udp.send(DatagramPacket(valid, valid.size, target))
        assertNoDatagram(udp)
        assertTrue(calls.isEmpty())
        allowUdp.set(true)
        val fragment = valid.clone().apply { this[2] = 1 }
        udp.send(DatagramPacket(fragment, fragment.size, target))
        assertNoDatagram(udp)
        assertTrue(calls.isEmpty())
        val domain = byteArrayOf(0, 0, 0, 3, 1, 120, 0, 53, 42)
        udp.send(DatagramPacket(domain, domain.size, target))
        assertNoDatagram(udp)
        assertTrue(calls.isEmpty())
        udp.send(DatagramPacket(valid, valid.size, target))
        val reply = DatagramPacket(ByteArray(128), 128)
        udp.soTimeout = 3_000
        udp.receive(reply)
        assertArrayEquals(valid, reply.data.copyOf(reply.length))
        assertEquals(1, calls.size)
        assertEquals(udp.localPort, calls.single().first.classifierUdpPort)
        assertEquals(WindowsDirectTransport.UDP, calls.single().second.transport)
        val empty = valid.copyOf(valid.size - 1)
        udp.send(DatagramPacket(empty, empty.size, target))
        val emptyReply = DatagramPacket(ByteArray(128), 128)
        udp.receive(emptyReply)
        assertArrayEquals(empty, emptyReply.data.copyOf(emptyReply.length))
        assertEquals(1, calls.size)
        DatagramSocket(InetSocketAddress(loopback, 0)).use { other ->
            other.soTimeout = 500
            other.send(DatagramPacket(valid, valid.size, target))
            assertNoDatagram(other)
        }
        val ipv6 = byteArrayOf(0, 0, 0, 4, 0x20, 1, 0x0d, -72) +
            ByteArray(11) + byteArrayOf(1, 0, 53, 42)
        udp.send(DatagramPacket(ipv6, ipv6.size, target))
        val ipv6Reply = DatagramPacket(ByteArray(128), 128)
        udp.receive(ipv6Reply)
        assertArrayEquals(ipv6, ipv6Reply.data.copyOf(ipv6Reply.length))
        assertEquals("2001:db8::1", calls.last().second.address)
        assertEquals(2, calls.size)
    }

    private fun assertNoDatagram(socket: DatagramSocket) {
        assertThrows(java.net.SocketTimeoutException::class.java) {
            socket.receive(DatagramPacket(ByteArray(128), 128))
        }
    }

    private fun assertDisconnected(input: DataInputStream) {
        try {
            assertEquals(-1, input.read())
        } catch (_: SocketException) {
            // A peer may reset a connection with unread request bytes.
        }
    }

    private fun assertReply(input: DataInputStream): Int {
        assertEquals(5, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        assertEquals(1, input.readUnsignedByte())
        assertArrayEquals(loopback.address, ByteArray(4).also(input::readFully))
        return input.readUnsignedShort()
    }

    private class EchoFlow(datagram: Boolean = false) : WindowsDirectClientFlow {
        private val incoming = PipedInputStream(65_536)
        private val serverOutput = PipedOutputStream(incoming)
        private val serverInput = PipedInputStream(65_536)
        private val outgoing = PipedOutputStream(serverInput)
        override val input = DataInputStream(incoming)
        override val output = DataOutputStream(outgoing)
        private val worker = Thread({
            val source = DataInputStream(serverInput)
            val target = DataOutputStream(serverOutput)
            try {
                while (true) {
                    val length = source.readUnsignedShort()
                    val bytes = ByteArray(length).also(source::readFully)
                    target.writeShort(length)
                    target.write(bytes)
                    target.flush()
                    if (!datagram && length == 0) break
                }
            } catch (_: IOException) {
                // Closing the fixture ends its worker.
            }
        }, "direct-test-echo").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            incoming.close()
            outgoing.close()
            serverInput.close()
            serverOutput.close()
            worker.join(1_000)
        }
    }
}
