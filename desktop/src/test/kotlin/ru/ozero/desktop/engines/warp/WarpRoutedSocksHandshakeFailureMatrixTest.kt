package ru.ozero.desktop.engines.warp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksHandshakeFailureMatrixTest {
    @Test
    fun `SOCKS negotiation rejects bad version empty methods and methods without password auth`() {
        val server = WarpRoutedSocksServer(routeActive = { true })
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                client.getOutputStream().apply {
                    write(byteArrayOf(4, 1, 2))
                    flush()
                }
                assertEquals(-1, input.read())
            }

            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                client.getOutputStream().apply {
                    write(byteArrayOf(5, 0))
                    flush()
                }
                assertEquals(-1, input.read())
            }

            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                client.getOutputStream().apply {
                    write(byteArrayOf(5, 1, 0))
                    flush()
                }
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0xff, input.readUnsignedByte())
                assertEquals(-1, input.read())
            }
        } finally {
            server.close()
        }
        assertTrue(server.isClosed())
    }

    @Test
    fun `username password authentication rejects malformed versions lengths and wrong credentials`() {
        val server = WarpRoutedSocksServer(routeActive = { true })
        val endpoint = server.start()
        try {
            listOf(
                byteArrayOf(2, 1, 1, 1),
                byteArrayOf(1, 0),
                byteArrayOf(1, 1, 'u'.code.toByte(), 0),
            ).forEach { authPayload ->
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    output.write(byteArrayOf(5, 1, 2))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(2, input.readUnsignedByte())
                    output.write(authPayload)
                    output.flush()
                    assertEquals(-1, input.read())
                }
            }

            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 2))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(2, input.readUnsignedByte())

                val username = "wrong".toByteArray(Charsets.US_ASCII)
                val password = "credentials".toByteArray(Charsets.US_ASCII)
                output.write(byteArrayOf(1, username.size.toByte()) + username)
                output.write(byteArrayOf(password.size.toByte()) + password)
                output.flush()
                assertEquals(1, input.readUnsignedByte())
                assertEquals(1, input.readUnsignedByte())
                assertEquals(-1, input.read())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `TCP CONNECT returns host unreachable when every resolved target is denied`() {
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { error("numeric targets must not use DNS") },
            destinationAllowed = { false },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0x1f, 0x90.toByte()))
                output.flush()
                val reply = ByteArray(10).also(input::readFully).map { it.toInt() and 0xff }
                assertEquals(listOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0), reply)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `route activity callback exceptions fail closed during startup`() {
        val server = WarpRoutedSocksServer(routeActive = { throw IllegalStateException("route probe failed") })

        assertThrows(IllegalStateException::class.java) {
            // start wraps resource cleanup but preserves the original failed route check.
            server.start()
        }
        assertTrue(server.isClosed())
        server.close()
        assertFalse(runCatching { server.start() }.isSuccess)
    }

    @Test
    fun `method count over the negotiation limit is rejected without waiting for the list`() {
        WarpRoutedSocksServer(routeActive = { true }).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                client.getOutputStream().write(byteArrayOf(5, 33))
                assertEquals(-1, client.getInputStream().read())
            }
        }
    }

    @Test
    fun `lease lost during scoped connect releases the child before denying the client`() {
        val revoked = ThreadLocal.withInitial { false }
        val released = AtomicBoolean()
        val connector = WarpTargetSocketConnector { target, _ ->
            revoked.set(true)
            WarpTargetSocketConnection(target, Socket()) { released.set(true) }
        }
        val server = WarpRoutedSocksServer(
            routeActive = { !revoked.get() },
            destinationAllowed = { it.isLoopbackAddress },
            warpTargetSocketConnector = connector,
        )
        server.use {
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 80))
                assertEquals(listOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10).map { it.toInt() })
                assertTrue(released.get())
                assertEquals(-1, input.read())
            }
        }
    }

    @Test
    fun `inactive startup retains connector cleanup failure and retries it once`() {
        var attempts = 0
        val failure = IOException("route cleanup failed")
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
                error("inactive lease")

            override fun close() {
                if (++attempts == 1) throw failure
            }
        }
        val server = WarpRoutedSocksServer(routeActive = { false }, warpTargetSocketConnector = connector)
        val rejected = assertThrows(IllegalStateException::class.java) { server.start() }
        assertEquals(failure, rejected.suppressed.single())
        assertTrue(server.isClosed())
        server.close()
        server.close()
        assertEquals(2, attempts)
    }

    @Test
    fun `revocation before negotiation closes silently and never reaches a connector`() {
        val server = revokeClientLeaseOnProbe(1)
        server.use {
            val endpoint = it.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                assertEquals(-1, client.getInputStream().read())
            }
            assertFalse(server.isClosed())
        }
    }

    @Test
    fun `revocation after authentication or before resolution denies the request without opening a flow`() {
        verifyRevokedRequest(2, 1)
        verifyRevokedRequest(3, 1)
        verifyRevokedRequest(3, 3)
    }

    private fun verifyRevokedRequest(probe: Int, command: Byte) {
        // UDP is available only without a scoped TCP connector.
        revokeClientLeaseOnProbe(probe, scoped = command != 3.toByte()).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, command, 0, 1, 127, 0, 0, 1, 0, 80))
                assertEquals(listOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10).map { it.toInt() })
                assertEquals(-1, input.read())
            }
            assertFalse(server.isClosed())
        }
    }

    private fun revokeClientLeaseOnProbe(probe: Int, scoped: Boolean = true): WarpRoutedSocksServer {
        val owner = Thread.currentThread()
        val checks = ThreadLocal.withInitial { 0 }
        return WarpRoutedSocksServer(
            routeActive = {
                val caller = Thread.currentThread()
                if (caller === owner || caller.name == "ozero-warp-routed-socks") {
                    true
                } else {
                    checks.set(checks.get() + 1)
                    checks.get() < probe
                }
            },
            warpTargetSocketConnector = if (scoped) {
                WarpTargetSocketConnector { _, _ -> error("Revoked flow") }
            } else {
                null
            },
            destinationAllowed = { it.isLoopbackAddress },
        )
    }

    @Test
    fun `an upstream with unavailable streams releases its scoped route and closes the client`() {
        val released = AtomicBoolean()
        val connector = WarpTargetSocketConnector { target, _ ->
            WarpTargetSocketConnection(target, Socket()) { released.set(true) }
        }
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            warpTargetSocketConnector = connector,
            destinationAllowed = { it.isLoopbackAddress },
        )
        server.use {
            val endpoint = it.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                authenticate(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 80))
                assertEquals(listOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10).map { it.toInt() })
                assertEquals(-1, input.read())
            }
        }
        assertTrue(released.get())
    }

    @Test
    fun `a failed upstream timeout setting releases the scoped connection before client EOF`() {
        val upstream = object : Socket() {
            override fun setSoTimeout(timeout: Int) = throw IOException("upstream closed during setup")
        }
        val released = AtomicBoolean()
        val server = scopedServer(upstream, released)
        server.use {
            openConnect(it.start()).use { client ->
                assertEquals(-1, client.getInputStream().read())
                assertTrue(upstream.isClosed)
                assertTrue(released.get())
                assertFalse(server.isClosed())
            }
        }
    }

    @Test
    fun `a downstream read that completes after route revocation never reaches the client`() {
        val revoked = ThreadLocal.withInitial { false }
        val read = AtomicBoolean()
        val upstream = object : Socket() {
            override fun getOutputStream() = ByteArrayOutputStream()

            override fun getInputStream() = object : ByteArrayInputStream(byteArrayOf(42)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    read.set(true)
                    revoked.set(true)
                    return count
                }
            }
        }
        val released = AtomicBoolean()
        scopedServer(upstream, released) { !revoked.get() }.use { server ->
            openConnect(server.start()).use { client ->
                val input = client.getInputStream()
                assertEquals(listOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10).map { it.toInt() })
                assertEquals(-1, input.read())
                assertTrue(read.get())
            }
        }
        assertTrue(released.get())
    }

    @Test
    fun `shutdown reports a blocked downstream read until the relay thread exits`() {
        val reading = CountDownLatch(1)
        val unblock = CompletableFuture<Unit>()
        val upstream = object : Socket() {
            override fun getOutputStream() = ByteArrayOutputStream()

            override fun getInputStream() = object : ByteArrayInputStream(byteArrayOf()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    reading.countDown()
                    unblock.join()
                    return -1
                }
            }
        }
        val released = AtomicBoolean()
        val server = scopedServer(upstream, released)
        try {
            openConnect(server.start()).use { client ->
                assertEquals(10, client.getInputStream().readNBytes(10).size)
                assertTrue(reading.await(3, TimeUnit.SECONDS))
                val failure = assertThrows(IOException::class.java) { server.close(1_000) }
                assertEquals("WARP SOCKS relay thread did not stop", failure.message)
                assertTrue(server.isClosed())
            }
        } finally {
            unblock.complete(Unit)
            server.close()
        }
        assertTrue(released.get())
    }

    private fun scopedServer(
        upstream: Socket,
        released: AtomicBoolean,
        routeActive: () -> Boolean = { true },
    ) = WarpRoutedSocksServer(
        routeActive = routeActive,
        warpTargetSocketConnector = WarpTargetSocketConnector { target, _ ->
            WarpTargetSocketConnection(target, upstream) { released.set(true) }
        },
        destinationAllowed = { it.isLoopbackAddress },
    )

    @Test
    fun `refused direct loopback connection reports host unreachable and closes the client`() {
        val server = WarpRoutedSocksServer(routeActive = { true }, destinationAllowed = { it.isLoopbackAddress })
        server.use {
            val endpoint = it.start()
            Socket().use { reserved ->
                reserved.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                openConnect(endpoint, reserved.localPort).use { client ->
                    val input = client.getInputStream()
                    assertEquals(listOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10).map { it.toInt() })
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    private fun openConnect(endpoint: WarpRoutedSocksEndpoint, port: Int = 80): Socket {
        val socket = Socket(endpoint.host, endpoint.port)
        try {
            socket.soTimeout = 2_000
            val output = socket.getOutputStream()
            authenticate(DataInputStream(socket.getInputStream()), output, endpoint)
            output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), port.toByte()))
            return socket
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    private fun authenticate(
        input: DataInputStream,
        output: java.io.OutputStream,
        endpoint: WarpRoutedSocksEndpoint,
    ) {
        output.write(byteArrayOf(5, 1, 2))
        output.flush()
        assertEquals(5, input.readUnsignedByte())
        assertEquals(2, input.readUnsignedByte())
        val username = endpoint.username.toByteArray(Charsets.US_ASCII)
        val password = endpoint.password.toByteArray(Charsets.US_ASCII)
        output.write(byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(password.size.toByte()) + password)
        output.flush()
        assertEquals(1, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
        username.fill(0)
        password.fill(0)
    }
}
