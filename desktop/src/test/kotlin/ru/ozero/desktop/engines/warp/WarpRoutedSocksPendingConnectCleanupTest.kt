package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksPendingConnectCleanupTest {
    @Test
    fun `failed shared route close can be retried after stopping the listener`() {
        var attempts = 0
        val failure = IOException("shared route still busy")
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
                error("No client should connect")

            override fun close() {
                if (++attempts == 1) throw failure
            }
        }
        val server = WarpRoutedSocksServer(routeActive = { true }, warpTargetSocketConnector = connector)
        server.start()
        try {
            assertSame(failure, assertThrows(IOException::class.java) { server.close() })
            assertTrue(server.isClosed())
            assertThrows(IllegalStateException::class.java) { server.start() }
            server.close()
            server.close()
            assertEquals(2, attempts)
        } finally {
            server.close()
        }
    }

    @Test
    fun `owned DNS is allocated only for a hostname and failed cleanup is retained`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val resolved = CountDownLatch(1)
        var closes = 0
        val resolver = WarpRoutedSocksServer.OwnedHostnameResolver(
            lookup = { host ->
                assertEquals("target.example", host)
                events += "lookup"
                resolved.countDown()
                emptyArray()
            },
            closeOwner = {
                events += "dns"
                if (++closes == 1) throw IOException("DNS retirement failed")
            },
        )
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            createOwnedHostnameResolver = {
                events += "allocate"
                resolver
            },
        )
        val endpoint = server.start()
        try {
            assertTrue(events.isEmpty())
            assertEquals(4, requestHostname(endpoint))
            assertTrue(resolved.await(3, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { server.close() }
            assertEquals(listOf("allocate", "lookup", "dns"), events.toList())
            server.close()
            server.close()
            assertEquals(listOf("allocate", "lookup", "dns", "dns"), events.toList())
        } finally {
            server.close()
        }
    }

    @Test
    fun `an externally supplied hostname resolver never creates the owned DNS client`() {
        val lookedUp = CountDownLatch(1)
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = {
                lookedUp.countDown()
                emptyArray()
            },
            createOwnedHostnameResolver = { error("injected DNS remains caller-owned") },
        ).use { server ->
            assertEquals(4, requestHostname(server.start()))
            assertTrue(lookedUp.await(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `narrow scoped relay rejects hostnames without allocating DNS or dialing`() {
        WarpRoutedSocksServer(
            routeActive = { true },
            warpTargetSocketConnector = WarpTargetSocketConnector { _, _ -> error("no dial expected") },
            createOwnedHostnameResolver = { error("narrow scope must not resolve hostnames") },
        ).use { server ->
            assertEquals(8, requestHostname(server.start()))
        }
    }

    private fun requestHostname(endpoint: WarpRoutedSocksEndpoint): Int =
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 3_000
            val input = DataInputStream(client.getInputStream())
            authenticate(input, client, endpoint)
            val host = "target.example".toByteArray(Charsets.US_ASCII)
            client.getOutputStream().apply {
                write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(1, 187.toByte()))
                flush()
            }
            ByteArray(10).also(input::readFully)[1].toInt()
        }

    @Test
    fun `shutdown during scoped connect retains the shared route until the child is released`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val closeFailure = AtomicReference<Throwable?>()
        val childClosed = CountDownLatch(1)
        lateinit var server: WarpRoutedSocksServer
        val connector = object : WarpTargetSocketConnector {
            override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
                closeFailure.set(runCatching { server.close() }.exceptionOrNull())
                return WarpTargetSocketConnection(
                    target,
                    Socket(),
                    AutoCloseable {
                        events += "child"
                        childClosed.countDown()
                    },
                )
            }

            override fun close() {
                events += "shared"
            }
        }
        server = WarpRoutedSocksServer(
            routeActive = { true },
            destinationAllowed = { true },
            warpTargetSocketConnector = connector,
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                authenticate(input, client, endpoint)
                client.getOutputStream().apply {
                    write(byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 175.toByte(), 50, 1, 187.toByte()))
                    flush()
                }
                assertTrue(childClosed.await(5, TimeUnit.SECONDS))
                assertTrue(closeFailure.get() is IOException)
                assertTrue(server.isClosed())
                assertEquals(listOf("child"), events.toList())
            }
            server.close()
            assertEquals(listOf("child", "shared"), events.toList())
            server.close()
            assertEquals(listOf("child", "shared"), events.toList())
        } finally {
            server.close()
        }
    }

    @Test
    fun `mixed DNS answers only connect to destinations allowed by policy`() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val denied = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))
        val checked = Collections.synchronizedList(mutableListOf<InetAddress>())
        ServerSocket(0, 1, loopback).use { upstream ->
            upstream.soTimeout = 3_000
            val server = WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = { host ->
                    check(host == "target.example")
                    arrayOf(denied, loopback)
                },
                destinationAllowed = { address ->
                    checked += address
                    address == loopback
                },
            )
            val endpoint = server.start()
            try {
                verifyMixedDnsExchange(upstream, endpoint, checked, denied, loopback)
            } finally {
                server.close()
            }
            assertFalse(runCatching { server.start() }.isSuccess)
        }
    }

    private fun verifyMixedDnsExchange(
        upstream: ServerSocket,
        endpoint: WarpRoutedSocksEndpoint,
        checked: List<InetAddress>,
        denied: InetAddress,
        loopback: InetAddress,
    ) {
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 3_000
            val input = DataInputStream(client.getInputStream())
            authenticate(input, client, endpoint)
            val host = "target.example".toByteArray(Charsets.US_ASCII)
            val port = upstream.localPort
            client.getOutputStream().apply {
                write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host)
                write(byteArrayOf((port shr 8).toByte(), port.toByte()))
                flush()
            }
            val reply = ByteArray(10).also(input::readFully)
            assertEquals(0, reply[1].toInt())
            assertEquals(listOf(denied, loopback, loopback), checked.toList())
            upstream.accept().use { peer ->
                peer.soTimeout = 3_000
                client.getOutputStream().write(42)
                assertEquals(42, peer.getInputStream().read())
                peer.getOutputStream().write(43)
                assertEquals(43, input.read())
            }
        }
    }

    private fun authenticate(input: DataInputStream, client: Socket, endpoint: WarpRoutedSocksEndpoint) {
        val output = client.getOutputStream()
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
}
