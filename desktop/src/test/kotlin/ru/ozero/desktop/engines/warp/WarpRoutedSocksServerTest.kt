package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksServerTest {
    @Test
    fun `close retains the shared route while a scoped connection is being opened`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val childClosed = CountDownLatch(1)
        val connectorCloses = AtomicInteger()
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
                entered.countDown()
                while (true) {
                    try {
                        check(release.await(3, TimeUnit.SECONDS))
                        break
                    } catch (_: InterruptedException) {
                        // The broker may still be opening a child after worker shutdown.
                    }
                }
                return WarpTargetSocketConnection(target, Socket(), AutoCloseable { childClosed.countDown() })
            }

            override fun close() {
                connectorCloses.incrementAndGet()
            }
        }
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            destinationAllowed = { true },
            warpTargetSocketConnector = connector,
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(443))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertThrows(IOException::class.java) { server.close(100) }
                assertEquals(0, connectorCloses.get())
                release.countDown()
                assertTrue(childClosed.await(2, TimeUnit.SECONDS))
            }
        } finally {
            release.countDown()
            server.close()
        }
        assertEquals(1, connectorCloses.get())
    }

    @Test
    fun `explicit close waits for a late owned child and releases child before parent`() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CompletableFuture<Unit>()
        val childClosed = AtomicBoolean()
        val parentClosed = AtomicInteger()
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
                entered.countDown()
                try {
                    release.get()
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    release.join()
                }
                return WarpTargetSocketConnection(target, Socket(), AutoCloseable { childClosed.set(true) })
            }

            override fun close() {
                check(childClosed.get())
                parentClosed.incrementAndGet()
            }
        }
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            destinationAllowed = { true },
            warpTargetSocketConnector = connector,
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(443))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val closing = CompletableFuture.runAsync { server.close() }
                assertTrue(interrupted.await(2, TimeUnit.SECONDS))
                assertThrows(TimeoutException::class.java) { closing.get(50, TimeUnit.MILLISECONDS) }
                assertEquals(0, parentClosed.get())
                release.complete(Unit)
                closing.get(3, TimeUnit.SECONDS)
                assertTrue(childClosed.get())
            }
        } finally {
            release.complete(Unit)
            server.close()
        }
        assertEquals(1, parentClosed.get())
    }

    @Test
    fun `failed startup closes the server and prevents retry with wiped credentials`() {
        val server = WarpRoutedSocksServer({ false })

        assertFalse(runCatching { server.start() }.isSuccess)
        assertTrue(server.isClosed())
        assertFalse(runCatching { server.start() }.isSuccess)
        server.close()
        server.close()
        assertTrue(server.isClosed())
    }

    @Test
    fun `close rejects a client waiting to authenticate and is idempotent`() {
        val server = WarpRoutedSocksServer({ true })
        val endpoint = server.start()
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 2_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            output.write(byteArrayOf(5, 1, 2))
            output.flush()
            assertEquals(5, input.readUnsignedByte())
            assertEquals(2, input.readUnsignedByte())

            server.close()
            server.close()
            runCatching {
                val username = endpoint.username.toByteArray(Charsets.US_ASCII)
                val password = endpoint.password.toByteArray(Charsets.US_ASCII)
                try {
                    output.write(
                        byteArrayOf(1, username.size.toByte()) + username +
                            byteArrayOf(password.size.toByte()) + password
                    )
                    output.flush()
                } finally {
                    username.fill(0)
                    password.fill(0)
                }
            }
            val firstPostCloseByte = try {
                input.read()
            } catch (_: SocketException) {
                -1
            }
            assertEquals(-1, firstPostCloseByte)
        }
    }

    @Test
    fun `closing WARP SOCKS server closes its shared target route connector`() {
        val closeCalls = AtomicInteger()
        val connector = object : WarpTargetSocketConnector {
            override fun connect(
                target: InetSocketAddress,
                timeoutMillis: Int,
            ): WarpTargetSocketConnection = throw IOException("no client should connect")

            override fun close() {
                closeCalls.incrementAndGet()
            }
        }
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { emptyArray() },
            warpTargetSocketConnector = connector,
        )
        server.start()

        server.close()
        server.close()

        assertEquals(1, closeCalls.get())
    }

    @Test
    fun `failed shared target route cleanup is retried when server close is repeated`() {
        val closeCalls = AtomicInteger()
        val connector = object : WarpTargetSocketConnector {
            override fun connect(
                target: InetSocketAddress,
                timeoutMillis: Int,
            ): WarpTargetSocketConnection = throw IOException("no client should connect")

            override fun close() {
                if (closeCalls.incrementAndGet() == 1) throw IOException("route cleanup failed")
            }
        }
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { emptyArray() },
            warpTargetSocketConnector = connector,
        )
        server.start()

        assertThrows(IOException::class.java) { server.close() }
        assertEquals(1, closeCalls.get())
        server.close()
        server.close()

        assertEquals(2, closeCalls.get())
    }

    @Test
    fun `server closes child sockets before releasing its shared target route`() {
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val remote = InetAddress.getByName(WARP_SOCKS_TEST_TELEGRAM_ENDPOINT)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val childClosed = CountDownLatch(1)
            val connector = object : WarpTargetSocketConnector {
                override fun connect(
                    target: InetSocketAddress,
                    timeoutMillis: Int,
                ): WarpTargetSocketConnection {
                    val socket = Socket().apply {
                        connect(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, upstream.localPort), timeoutMillis)
                    }
                    return WarpTargetSocketConnection(
                        target, socket,
                        AutoCloseable {
                            events += "child-socket"
                            childClosed.countDown()
                        }
                    )
                }

                override fun close() {
                    events += "shared-route"
                }
            }
            val server = WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = { arrayOf(remote) },
                destinationAllowed = { it == remote },
                warpTargetSocketConnector = connector,
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(warpSocksConnectRequest(remote, WARP_SOCKS_TEST_TELEGRAM_WSS_PORT))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                    output.write(byteArrayOf(71))
                    output.flush()
                    assertEquals(71, input.read())
                }
                assertTrue(childClosed.await(2, TimeUnit.SECONDS))
                assertEquals(listOf("child-socket"), events.toList())
            } finally {
                server.close()
            }

            assertEquals(listOf("child-socket", "shared-route"), events.toList())
            assertTrue(upstreamThread.joinWarpSocksTestThread())
        }
    }

    @Test
    fun `failed child flow cleanup keeps the shared route until retry succeeds`() {
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    runCatching { socket.getInputStream().copyTo(socket.getOutputStream()) }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val remote = InetAddress.getByName(WARP_SOCKS_TEST_TELEGRAM_ENDPOINT)
            val failFlowCleanup = AtomicBoolean(true)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val connector = object : WarpTargetSocketConnector {
                override fun connect(
                    target: InetSocketAddress,
                    timeoutMillis: Int,
                ): WarpTargetSocketConnection {
                    val socket = Socket().apply {
                        connect(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, upstream.localPort), timeoutMillis)
                    }
                    return WarpTargetSocketConnection(
                        target, socket,
                        AutoCloseable {
                            if (failFlowCleanup.get()) throw IOException("flow permit cleanup failed")
                            events += "flow-permit"
                        }
                    )
                }

                override fun close() {
                    events += "shared-route"
                }
            }
            val server = WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = { arrayOf(remote) },
                destinationAllowed = { it == remote },
                warpTargetSocketConnector = connector,
            )
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(remote, WARP_SOCKS_TEST_TELEGRAM_WSS_PORT))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                input.readFully(ByteArray(8))

                assertThrows(IOException::class.java) { server.close() }
                assertTrue("shared-route" !in events)

                failFlowCleanup.set(false)
                server.close()
                assertEquals(listOf("flow-permit", "shared-route"), events.toList())
            }

            assertTrue(upstreamThread.joinWarpSocksTestThread())
        }
    }

    @Test
    fun `server refuses to bind without an active route lease`() {
        val server = WarpRoutedSocksServer({ false })
        try {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) { server.start() }
        } finally {
            server.close()
        }
    }

    @Test
    fun `start reuses the listener and route loss closes active UDP clients and relay`() {
        val routeActive = AtomicBoolean(true)
        val routeRevoked = CountDownLatch(1)
        val server = WarpRoutedSocksServer(
            routeActive = {
                if (!routeActive.get()) routeRevoked.countDown()
                routeActive.get()
            },
        )
        val endpoint = server.start()
        try {
            assertEquals(endpoint, server.start())
            Socket(endpoint.host, endpoint.port).use { control ->
                control.soTimeout = 2_000
                val input = DataInputStream(control.getInputStream())
                val output = control.getOutputStream()
                handshake(input, output, endpoint)
                output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                val reply = ByteArray(10).also(input::readFully).map { it.toInt() and 0xff }
                assertEquals(5, reply[0])
                assertEquals(0, reply[1])
                val relayPort = (reply[8] shl 8) or reply[9]
                assertTrue(relayPort in 1..65_535)

                routeActive.set(false)
                assertTrue(routeRevoked.await(2, TimeUnit.SECONDS))
                assertEquals(-1, input.read())
            }
            // The UDP worker closes its own control socket as soon as the lease disappears;
            // the accept loop closes the listener on its next route poll (up to 500 ms later).
            server.close()
            assertTrue(server.isClosed())
        } finally {
            server.close()
        }
    }

    @Test
    fun `accept loop rejects a newly accepted client when route lease expires`() {
        val routeChecks = AtomicInteger()
        val routeExpiredAtAccept = CountDownLatch(1)
        val server = WarpRoutedSocksServer(
            routeActive = {
                val check = routeChecks.incrementAndGet()
                if (check >= 3) routeExpiredAtAccept.countDown()
                check < 3
            },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                assertTrue(routeExpiredAtAccept.await(2, TimeUnit.SECONDS))
                assertEquals(-1, client.getInputStream().read())
            }
            val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!server.isClosed() && System.nanoTime() < closeDeadline) {
                Thread.yield()
            }
            assertTrue(server.isClosed())
        } finally {
            server.close()
        }
    }

    @Test
    fun `closing before start is idempotent and permanently prevents listener creation`() {
        val server = WarpRoutedSocksServer({ true })

        server.close()
        server.close()

        assertTrue(server.isClosed())
        assertThrows(IllegalStateException::class.java) { server.start() }
    }
}
