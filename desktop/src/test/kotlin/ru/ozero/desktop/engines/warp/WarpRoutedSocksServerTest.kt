package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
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
                output.write(connectRequest(443))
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
                output.write(connectRequest(443))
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
    fun `scoped connector rejects UDP instead of relaying outside its route`() {
        val opens = AtomicInteger()
        WarpRoutedSocksServer(
            routeActive = { true },
            warpTargetSocketConnector = WarpTargetSocketConnector { _, _ ->
                opens.incrementAndGet()
                throw IOException("Unexpected upstream")
            },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectRequest(0).apply { this[1] = 3 })
                assertArrayEquals(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
            }
        }
        assertEquals(0, opens.get())
    }

    @Test
    fun `UDP rejects malformed domains before resolution and keeps serving the pinned client`() {
        val resolutions = java.util.concurrent.ConcurrentLinkedQueue<String>()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { host ->
                resolutions.add(host)
                arrayOf(LOOPBACK)
            },
            destinationAllowed = { it == LOOPBACK },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { control ->
                control.soTimeout = 3_000
                val input = DataInputStream(control.getInputStream())
                val output = control.getOutputStream()
                handshake(input, output, endpoint)
                DatagramSocket(0, LOOPBACK).use { source ->
                    val associate = connectRequest(source.localPort)
                    associate[1] = 3
                    associate.fill(0, 4, 8)
                    output.write(associate)
                    assertArrayEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1), input.readNBytes(8))
                    val relay = InetSocketAddress(LOOPBACK, input.readUnsignedShort())
                    verifyUdpFrames(source, relay)
                }
            }
        }
        assertEquals(listOf("valid-host.example", "valid-host.example"), resolutions.toList())
    }

    private fun verifyUdpFrames(source: DatagramSocket, relay: InetSocketAddress) {
        DatagramSocket(0, LOOPBACK).use { target ->
            target.soTimeout = 3_000
            fun domain(name: String) = connectDomainRequest(name, target.localPort).apply { fill(0, 0, 2) }
            val valid = domain("valid-host.example")
            val invalid = listOf(
                valid.clone().apply { this[1] = 1 },
                valid.clone().apply { this[4] = 0 },
                valid.clone().apply { this[4] = 254.toByte() },
                valid.clone().apply { this[4] = 253.toByte() },
                domain("bad-host.example."),
                domain("bad_host.example"),
                byteArrayOf(0, 0, 0, 4) + ByteArray(15),
            )
            invalid.forEach { frame -> source.send(DatagramPacket(frame, frame.size, relay)) }
            for (payload in listOf(17, 18)) {
                val frame = valid + payload.toByte()
                source.send(DatagramPacket(frame, frame.size, relay))
                val request = DatagramPacket(ByteArray(64), 64)
                target.receive(request)
                assertEquals(relay, request.socketAddress)
                assertArrayEquals(byteArrayOf(payload.toByte()), request.data.copyOf(request.length))
            }
        }
    }

    @Test
    fun `scoped CONNECT rejects domain names without a separate DNS connection`() {
        val lookups = AtomicInteger()
        val opens = AtomicInteger()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = {
                lookups.incrementAndGet()
                arrayOf(LOOPBACK)
            },
            warpTargetSocketConnector = WarpTargetSocketConnector { _, _ ->
                opens.incrementAndGet()
                throw IOException("Unexpected upstream")
            },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                handshake(input, client.getOutputStream(), endpoint)
                client.getOutputStream().write(connectDomainRequest("route.example", 443))
                assertArrayEquals(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
            }
        }
        assertEquals(0, lookups.get())
        assertEquals(0, opens.get())
    }

    @Test
    fun `CONNECT rechecks destination permission before opening a socket`() {
        val checks = AtomicInteger()
        val opens = AtomicInteger()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { arrayOf(LOOPBACK) },
            destinationAllowed = { checks.incrementAndGet() == 1 },
            warpTargetSocketConnector = WarpTargetSocketConnector { _, _ ->
                opens.incrementAndGet()
                throw IOException("Unexpected upstream")
            },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectRequest(443))
                assertArrayEquals(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
            }
        }
        assertEquals(2, checks.get())
        assertEquals(0, opens.get())
    }

    @Test
    fun `UDP source address comparison canonicalizes IPv4 mapped peers`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val mappedBytes = ByteArray(16).apply {
            this[10] = 0xff.toByte()
            this[11] = 0xff.toByte()
            this[12] = 127
            this[15] = 1
        }
        val mapped = Inet6Address.getByAddress(null, mappedBytes, 0)
        val ipv6Loopback = Inet6Address.getByAddress(null, ByteArray(16).apply { this[15] = 1 }, 0)

        val partial = Inet6Address.getByAddress(null, mappedBytes.clone().apply { this[11] = 0 }, 0)
        assertFalse(sameWarpSocksAddress(ipv4, partial))
        assertTrue(sameWarpSocksAddress(ipv4, mapped))
        assertTrue(normalizeWarpSocksAddress(mapped).isLoopbackAddress)
        assertFalse(sameWarpSocksAddress(ipv4, ipv6Loopback))
        assertEquals(ipv6Loopback, normalizeWarpSocksAddress(ipv6Loopback))
    }

    @Test
    fun `credential verifier buffers are wiped and holder drops immutable string references`() {
        val credentials = WarpRoutedSocksCredentials.create()
        val username = credentials.username
        val password = credentials.password
        val usernameBytes = username.toByteArray(Charsets.US_ASCII)
        val passwordBytes = password.toByteArray(Charsets.US_ASCII)

        assertFalse(credentials.matches(byteArrayOf(), passwordBytes))
        assertFalse(credentials.matches(usernameBytes, byteArrayOf()))
        assertTrue(credentials.matches(usernameBytes, passwordBytes))
        credentials.wipe()
        credentials.wipe()

        assertFalse(credentials.matches(usernameBytes, passwordBytes))
        assertEquals("", credentials.username)
        assertEquals("", credentials.password)
        val verifierFields = listOf("usernameBytes", "passwordBytes").map { name ->
            WarpRoutedSocksCredentials::class.java.getDeclaredField(name).apply { isAccessible = true }
        }
        verifierFields.forEach { field ->
            assertTrue((field.get(credentials) as ByteArray).all { it == 0.toByte() })
        }
        usernameBytes.fill(0)
        passwordBytes.fill(0)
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
    fun `TCP CONNECT relays only to permitted destination and closes before route release`() {
        val confirmedWarp = AtomicInteger()
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val routeActive = AtomicBoolean(true)
            val server = WarpRoutedSocksServer(
                routeActive::get,
                hostnameResolver = { error("Numeric IP destinations must not use DNS") },
                destinationAllowed = { it.isLoopbackAddress },
                onConfirmedWarpTcp = { confirmedWarp.incrementAndGet() },
            )
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectRequest(upstream.localPort))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                input.readFully(ByteArray(8))
                output.write(byteArrayOf(11, 12, 13))
                output.flush()
                assertEquals(11, input.read())
                assertEquals(12, input.read())
                assertEquals(13, input.read())
                assertEquals(0, confirmedWarp.get())
                routeActive.set(false)
                server.close()
                assertEquals(-1, input.read())
            }
            // The upstream echo thread observes the relay close asynchronously.
            upstreamThread.join(5_000)
            assertFalse(upstreamThread.isAlive)
        }
    }

    @Test
    fun `Telegram CONNECT uses the scoped WARP socket connector and closes its flow lease`() {
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val remote = InetAddress.getByName(TELEGRAM_ENDPOINT)
            val connectedTarget = AtomicReference<InetSocketAddress?>()
            val leaseCloses = AtomicInteger()
            val server = WarpRoutedSocksServer(
                { true },
                hostnameResolver = { arrayOf(remote) },
                destinationAllowed = { it == remote },
                warpTargetSocketConnector = WarpTargetSocketConnector { target, timeoutMillis ->
                    connectedTarget.set(target)
                    val socket = Socket().apply {
                        connect(InetSocketAddress(LOOPBACK, upstream.localPort), timeoutMillis)
                    }
                    WarpTargetSocketConnection(
                        target = target,
                        socket = socket,
                        perSocketClose = AutoCloseable { leaseCloses.incrementAndGet() },
                    )
                },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(connectRequest(remote, TELEGRAM_WSS_PORT))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                    output.write(byteArrayOf(51, 52))
                    output.flush()
                    assertEquals(51, input.read())
                    assertEquals(52, input.read())
                }
            } finally {
                server.close()
            }

            assertEquals(InetSocketAddress(remote, TELEGRAM_WSS_PORT), connectedTarget.get())
            assertEquals(1, leaseCloses.get())
            assertTrue(upstreamThread.joinResult())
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
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val remote = InetAddress.getByName(TELEGRAM_ENDPOINT)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val childClosed = CountDownLatch(1)
            val connector = object : WarpTargetSocketConnector {
                override fun connect(
                    target: InetSocketAddress,
                    timeoutMillis: Int,
                ): WarpTargetSocketConnection {
                    val socket = Socket().apply {
                        connect(InetSocketAddress(LOOPBACK, upstream.localPort), timeoutMillis)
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
                    output.write(connectRequest(remote, TELEGRAM_WSS_PORT))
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
            assertTrue(upstreamThread.joinResult())
        }
    }

    @Test
    fun `failed child flow cleanup keeps the shared route until retry succeeds`() {
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    runCatching { socket.getInputStream().copyTo(socket.getOutputStream()) }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val remote = InetAddress.getByName(TELEGRAM_ENDPOINT)
            val failFlowCleanup = AtomicBoolean(true)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            val connector = object : WarpTargetSocketConnector {
                override fun connect(
                    target: InetSocketAddress,
                    timeoutMillis: Int,
                ): WarpTargetSocketConnection {
                    val socket = Socket().apply {
                        connect(InetSocketAddress(LOOPBACK, upstream.localPort), timeoutMillis)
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
                output.write(connectRequest(remote, TELEGRAM_WSS_PORT))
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

            assertTrue(upstreamThread.joinResult())
        }
    }

    @Test
    fun `WARP socket connector rejects arbitrary TCP destinations without opening a flow lease`() {
        val arbitrary = InetAddress.getByName("1.1.1.1")
        val flowOpens = AtomicInteger()
        val server = WarpRoutedSocksServer(
            { true },
            destinationAllowed = { true },
            warpTargetSocketConnector = WarpTargetSocketConnector { target, _ ->
                if (target.address != InetAddress.getByName(TELEGRAM_ENDPOINT) || target.port != TELEGRAM_WSS_PORT) {
                    throw IOException("Only exact Telegram TCP/443 targets can receive a WARP flow lease")
                }
                flowOpens.incrementAndGet()
                error("The arbitrary target must be rejected before socket creation")
            },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectRequest(arbitrary, TELEGRAM_WSS_PORT))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(4, input.readUnsignedByte())
                input.readFully(ByteArray(8))
            }
        } finally {
            server.close()
        }
        assertEquals(0, flowOpens.get())
    }

    @Test
    fun `TCP CONNECT resolves hostname through injected secure resolver`() {
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer(
                { true },
                hostnameResolver = { hostname ->
                    assertEquals("target.example", hostname)
                    arrayOf(LOOPBACK)
                },
                destinationAllowed = { it.isLoopbackAddress },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(connectDomainRequest("target.example", upstream.localPort))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                    output.write(byteArrayOf(31, 32))
                    output.flush()
                    assertEquals(31, input.read())
                    assertEquals(32, input.read())
                }
                assertTrue(upstreamThread.joinResult())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `TCP CONNECT fails closed when secure hostname resolution fails`() {
        var lookupCount = 0
        var policyCheckCount = 0
        val confirmed = java.util.concurrent.atomic.AtomicInteger()
        val server = WarpRoutedSocksServer(
            { true },
            hostnameResolver = {
                lookupCount++
                throw UnknownHostException("Pinned DoH unavailable")
            },
            destinationAllowed = {
                policyCheckCount++
                true
            },
            onConfirmedWarpTcp = { confirmed.incrementAndGet() },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectDomainRequest("unavailable.example", 443))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(4, input.readUnsignedByte())
                input.readFully(ByteArray(8))
            }
            assertEquals(1, lookupCount)
            assertEquals(0, policyCheckCount)
            assertEquals(0, confirmed.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun `TCP CONNECT applies destination policy to secure DNS results`() {
        var policyCheckCount = 0
        val server = WarpRoutedSocksServer(
            { true },
            hostnameResolver = { arrayOf(LOOPBACK) },
            destinationAllowed = {
                policyCheckCount++
                false
            },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectDomainRequest("rejected.example", 443))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(4, input.readUnsignedByte())
                input.readFully(ByteArray(8))
            }
            assertEquals(1, policyCheckCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `TCP CONNECT fails closed when the WARP route disappears after hostname resolution`() {
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            var routeActive = true
            var resolverCalled = false
            val server = WarpRoutedSocksServer(
                routeActive = { routeActive },
                hostnameResolver = {
                    resolverCalled = true
                    routeActive = false
                    arrayOf(LOOPBACK)
                },
                destinationAllowed = { it.isLoopbackAddress },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(connectDomainRequest("route-loss.example", upstream.localPort))
                    output.flush()

                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(1, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                }
                assertTrue(resolverCalled)
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `UDP ASSOCIATE pins the client endpoint and relays a permitted datagram`() {
        val confirmed = AtomicInteger()
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 2_000
            val echoThread = Thread {
                val incoming = DatagramPacket(ByteArray(64), 64)
                upstream.receive(incoming)
                upstream.send(DatagramPacket(incoming.data, incoming.length, incoming.socketAddress))
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer(
                { true },
                destinationAllowed = { it.isLoopbackAddress },
                onConfirmedWarpUdp = { confirmed.incrementAndGet() },
            )
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { control ->
                control.soTimeout = 2_000
                val input = DataInputStream(control.getInputStream())
                val output = control.getOutputStream()
                handshake(input, output, endpoint)
                output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                assertEquals(1, input.readUnsignedByte())
                val bindAddress = ByteArray(4).also(input::readFully)
                assertTrue(
                    InetAddress.getByAddress(bindAddress).isLoopbackAddress,
                    "UDP relay must advertise its IPv4 loopback address: ${bindAddress.contentToString()}",
                )
                val relayPort = input.readUnsignedShort()

                DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { udpClient ->
                    udpClient.soTimeout = 2_000
                    val frame = byteArrayOf(
                        0, 0, 0, 1, 127, 0, 0, 1,
                        (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(),
                        42, 43,
                    )
                    udpClient.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                    val response = DatagramPacket(ByteArray(64), 64)
                    udpClient.receive(response)
                    assertArrayEquals(
                        byteArrayOf(
                            0, 0, 0, 1, 127, 0, 0, 1,
                            (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(), 42, 43,
                        ),
                        response.data.copyOf(response.length),
                    )

                    val unpinned = DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { other ->
                        other.soTimeout = 150
                        other.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                        val result = DatagramPacket(ByteArray(64), 64)
                        runCatching { other.receive(result) }.isSuccess
                    }
                    assertFalse(unpinned, "A second UDP source endpoint must not join an existing association")
                }
            }
            server.close()
            assertEquals(0, confirmed.get())
            assertTrue(echoThread.joinResult())
        }
    }

    @Test
    fun `UDP ASSOCIATE never forwards destinations rejected by route policy`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 200
            val policyEvaluated = CountDownLatch(1)
            val server = WarpRoutedSocksServer(
                { true },
                destinationAllowed = {
                    policyEvaluated.countDown()
                    false
                },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { control ->
                    control.soTimeout = 2_000
                    val input = DataInputStream(control.getInputStream())
                    val output = control.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    assertEquals(1, input.readUnsignedByte())
                    input.readFully(ByteArray(4))
                    val relayPort = input.readUnsignedShort()

                    DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { udpClient ->
                        val frame = byteArrayOf(
                            0, 0, 0, 1, 127, 0, 0, 1,
                            (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(), 42,
                        )
                        udpClient.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                    }

                    assertTrue(policyEvaluated.await(1, TimeUnit.SECONDS))
                    val forwarded = runCatching { upstream.receive(DatagramPacket(ByteArray(64), 64)) }
                    assertFalse(forwarded.isSuccess, "A policy-rejected UDP destination must not be forwarded")
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `UDP ASSOCIATE enforces the requested nonzero client port`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 2_000
            val echoThread = Thread {
                val request = DatagramPacket(ByteArray(64), 64)
                upstream.receive(request)
                upstream.send(DatagramPacket(request.data, request.length, request.socketAddress))
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
            val endpoint = server.start()
            try {
                DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { udpClient ->
                    udpClient.soTimeout = 2_000
                    Socket(endpoint.host, endpoint.port).use { control ->
                        val input = DataInputStream(control.getInputStream())
                        val output = control.getOutputStream()
                        handshake(input, output, endpoint)
                        val localPort = udpClient.localPort
                        output.write(
                            byteArrayOf(
                                5, 3, 0, 1, 127, 0, 0, 1,
                                (localPort shr 8).toByte(), localPort.toByte(),
                            )
                        )
                        output.flush()
                        input.readFully(ByteArray(4))
                        input.readFully(ByteArray(4))
                        val relayPort = input.readUnsignedShort()
                        val frame = byteArrayOf(
                            0, 0, 0, 1, 127, 0, 0, 1,
                            (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(), 77,
                        )

                        DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { wrongPortClient ->
                            wrongPortClient.soTimeout = 150
                            wrongPortClient.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                            val packet = DatagramPacket(ByteArray(64), 64)
                            assertFalse(
                                runCatching { wrongPortClient.receive(packet) }.isSuccess,
                                "A UDP packet from the wrong requested client port must not receive a reply",
                            )
                        }

                        udpClient.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                        val response = DatagramPacket(ByteArray(64), 64)
                        udpClient.receive(response)
                        assertEquals(77, response.data[10].toInt())
                    }
                }
                assertTrue(echoThread.joinResult())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `BIND and malformed control requests fail closed`() {
        val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(byteArrayOf(5, 2, 0, 1, 127, 0, 0, 1, 0, 80))
                output.flush()
                val bindReply = ByteArray(10).also(input::readFully).map { it.toInt() and 0xff }
                assertEquals(listOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0), bindReply)
            }
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 1, 1, 127, 0, 0, 1, 0, 80))
                output.flush()
                assertEquals(-1, input.read(), "A nonzero SOCKS RSV field must close the client")
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `SOCKS requires per-session credentials and refuses no-auth`() {
        val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 0))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0xff, input.readUnsignedByte())
                assertEquals(-1, input.read())
            }
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 2))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(2, input.readUnsignedByte())
                val wrongUser = "wrong-user".toByteArray(Charsets.US_ASCII)
                val wrongPass = "wrong-password".toByteArray(Charsets.US_ASCII)
                output.write(
                    byteArrayOf(1, wrongUser.size.toByte()) + wrongUser +
                        byteArrayOf(wrongPass.size.toByte()) + wrongPass
                )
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
    fun `SOCKS closes clients with invalid authentication version or empty credential fields`() {
        val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
        val endpoint = server.start()
        try {
            for (authentication in listOf(
                byteArrayOf(2, 1, 'u'.code.toByte(), 1, 'p'.code.toByte()),
                byteArrayOf(1, 0),
                byteArrayOf(1, 1, 'u'.code.toByte(), 0),
            )) {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    output.write(byteArrayOf(5, 1, 2))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(2, input.readUnsignedByte())
                    output.write(authentication)
                    output.flush()
                    assertEquals(-1, input.read(), "Malformed authentication fields must close the client")
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `UDP relay drops nonzero RSV FRAG unsupported ATYP and truncated frames`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 150
            val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    val output = control.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    input.readFully(ByteArray(4))
                    input.readFully(ByteArray(4))
                    val relayPort = input.readUnsignedShort()
                    DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { client ->
                        val malformed = listOf(
                            byteArrayOf(1, 0, 0, 1, 127, 0, 0, 1, 0, 53, 1),
                            byteArrayOf(0, 0, 1, 1, 127, 0, 0, 1, 0, 53, 1),
                            byteArrayOf(0, 0, 0, 2, 127, 0, 0, 1, 0, 53, 1),
                            byteArrayOf(0, 0, 0, 1, 127, 0),
                        )
                        malformed.forEach { frame ->
                            client.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                            val packet = DatagramPacket(ByteArray(64), 64)
                            assertFalse(
                                runCatching { upstream.receive(packet) }.isSuccess,
                                "Malformed UDP frames must not reach destinations",
                            )
                        }
                    }
                }
            } finally {
                server.close()
            }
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

    @Test
    fun `endpoint is loopback-only and injects only its port`() {
        val endpoint = WarpRoutedSocksEndpoint("127.0.0.1", 43210, "user-123", "secret-456")
        val config = endpoint.applyToEngineConfig("{\"socksPort\":1080}")
        assertTrue(config.contains("\"warpSocksPort\":43210"))
        assertTrue(config.contains("\"warpSocksUsername\":\"user-123\""))
        assertTrue(config.contains("\"warpSocksPassword\":\"secret-456\""))
        assertTrue(config.contains("\"socksPort\":1080"))
        assertFalse(config.contains("0.0.0.0"))
    }

    @Test
    fun `authenticated WARP socket factory relays TCP through the session endpoint`() {
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
            val endpoint = server.start()
            try {
                val socket = WarpSocksSocketFactory(endpoint.port, endpoint.username, endpoint.password).createSocket()
                socket.use {
                    it.soTimeout = 2_000
                    it.connect(InetSocketAddress("127.0.0.1", upstream.localPort), 2_000)
                    it.getOutputStream().write(byteArrayOf(21, 22))
                    it.getOutputStream().flush()
                    assertEquals(21, it.getInputStream().read())
                    assertEquals(22, it.getInputStream().read())
                }
                assertTrue(upstreamThread.joinResult())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `UDP refuses an unrelated client address or hostname before allocating a relay`() {
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { error("unexpected lookup") },
        ).use { server ->
            val endpoint = server.start()
            for (request in listOf(
                connectDomainRequest("peer.example", 1234),
                connectRequest(InetAddress.getByName("192.0.2.1"), 1234),
                byteArrayOf(5, 1, 0, 4) + InetAddress.getByName("2001:db8::1").address + byteArrayOf(1, 2),
            )) {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 3_000
                    val input = DataInputStream(client.getInputStream())
                    handshake(input, client.getOutputStream(), endpoint)
                    client.getOutputStream().write(request.apply { this[1] = 3 })
                    assertArrayEquals(byteArrayOf(5, 8, 0, 1) + ByteArray(6), input.readNBytes(10))
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    @Test
    fun `UDP preserves original domain framing and releases relay when control sends data`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val resolved = AtomicReference<String>()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { host ->
                resolved.set(host)
                arrayOf(InetAddress.getByName("::1"), loopback)
            },
            destinationAllowed = { it.isLoopbackAddress },
        ).use { server ->
            val endpoint = server.start()
            DatagramSocket(0, loopback).use { upstream ->
                upstream.soTimeout = 3_000
                verifyDomainRelay(endpoint, loopback, upstream, resolved)
            }
        }
    }

    @Test
    fun `idle TCP relay resumes traffic then fails closed on a route probe exception`() {
        val active = AtomicBoolean(true)
        val loopback = InetAddress.getByName("127.0.0.1")
        WarpRoutedSocksServer(
            routeActive = {
                check(active.get())
                true
            },
            destinationAllowed = { it.isLoopbackAddress },
        ).use { server ->
            val endpoint = server.start()
            ServerSocket(0, 1, loopback).use { target ->
                target.soTimeout = 3_000
                verifyIdleRelay(endpoint, target, active)
            }
        }
    }

    private fun verifyDomainRelay(
        endpoint: WarpRoutedSocksEndpoint,
        loopback: InetAddress,
        upstream: DatagramSocket,
        resolved: AtomicReference<String>,
    ) {
        DatagramSocket(0, loopback).use { source ->
            source.soTimeout = 3_000
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectRequest(source.localPort).apply { this[1] = 3 })
                assertArrayEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1), input.readNBytes(8))
                val relay = InetSocketAddress(loopback, input.readUnsignedShort())
                val header = connectDomainRequest("Relay.Example", upstream.localPort).apply {
                    this[0] = 0
                    this[1] = 0
                }
                val frame = header + byteArrayOf(12, 34)
                source.send(DatagramPacket(frame, frame.size, relay))
                val request = DatagramPacket(ByteArray(128), 128)
                upstream.receive(request)
                assertArrayEquals(byteArrayOf(12, 34), request.data.copyOf(request.length))
                assertEquals("relay.example", resolved.get())
                upstream.send(DatagramPacket(byteArrayOf(56), 1, request.socketAddress))
                val response = DatagramPacket(ByteArray(128), 128)
                source.receive(response)
                assertArrayEquals(header + byteArrayOf(56), response.data.copyOf(response.length))
                output.write(1)
                assertEquals(-1, input.read())
                DatagramSocket(relay).use { assertEquals(relay.port, it.localPort) }
            }
        }
    }

    private fun verifyIdleRelay(endpoint: WarpRoutedSocksEndpoint, target: ServerSocket, active: AtomicBoolean) {
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 3_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            handshake(input, output, endpoint)
            output.write(connectRequest(target.localPort))
            assertEquals(0, input.readNBytes(10)[1].toInt())
            target.accept().use { upstream ->
                upstream.soTimeout = 3_000
                client.soTimeout = 700
                assertThrows(java.net.SocketTimeoutException::class.java) { input.read() }
                client.soTimeout = 3_000
                output.write(11)
                assertEquals(11, upstream.getInputStream().read())
                upstream.getOutputStream().write(22)
                assertEquals(22, input.read())
                active.set(false)
                assertEquals(-1, input.read())
                assertEquals(-1, upstream.getInputStream().read())
            }
        }
    }

    private fun handshake(input: DataInputStream, output: java.io.OutputStream, endpoint: WarpRoutedSocksEndpoint) {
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
    }

    private fun connectRequest(port: Int): ByteArray = byteArrayOf(
        5, 1, 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), port.toByte(),
    )

    private fun connectRequest(address: InetAddress, port: Int): ByteArray = byteArrayOf(
        5, 1, 0, 1,
        *address.address,
        (port shr 8).toByte(), port.toByte(),
    )

    private fun connectDomainRequest(host: String, port: Int): ByteArray {
        val hostname = host.toByteArray(Charsets.US_ASCII)
        require(hostname.size in 1..255)
        return byteArrayOf(5, 1, 0, 3, hostname.size.toByte()) + hostname +
            byteArrayOf((port shr 8).toByte(), port.toByte())
    }

    private fun Thread.joinResult(): Boolean {
        join(TimeUnit.SECONDS.toMillis(2))
        return !isAlive
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        const val TELEGRAM_ENDPOINT = "149.154.175.50"
        const val TELEGRAM_WSS_PORT = 443
    }
}
