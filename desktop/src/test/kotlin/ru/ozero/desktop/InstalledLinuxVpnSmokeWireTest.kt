package ru.ozero.desktop

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(20)
class InstalledLinuxVpnSmokeWireTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val greeting = byteArrayOf(5, 1, 0)
    private val request = byteArrayOf(5, 1, 0, 1, 203.toByte(), 0, 113, 7)
    private val http = greeting + request + byteArrayOf(0x46, 0xa0.toByte())
    private val dns = greeting + request + byteArrayOf(0, 53)
    private val headers = "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\n\r\n"

    @Test
    fun `direct probes can be repeated and closing an idle listener is idempotent`() {
        val probe = DirectProbeServer("marker", probes = 3)
        probe.use {
            repeat(2) { assertEquals("marker", probe.request()) }
        }
        probe.close()
    }

    @Test
    fun `DNS checks compare the complete framed answer against the controlled response`() {
        for (reply in listOf(InstalledDnsProbe.response, InstalledDnsProbe.response.dropLast(1).toByteArray())) {
            ServerSocket(0, 1, loopback).use { server ->
                val serve = FutureTask<ByteArray> {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val query = socket.getInputStream().readNBytes(InstalledDnsProbe.query.size)
                        socket.getOutputStream().write(reply)
                        query
                    }
                }
                Thread(serve).apply {
                    isDaemon = true
                    start()
                }
                if (reply.contentEquals(InstalledDnsProbe.response)) {
                    InstalledDnsProbe.verify(loopback.hostAddress, server.localPort)
                } else {
                    assertThrows(IllegalStateException::class.java) {
                        InstalledDnsProbe.verify(loopback.hostAddress, server.localPort)
                    }
                }
                assertArrayEquals(InstalledDnsProbe.query, serve.get(3, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `invalid SOCKS negotiation and destination frames are rejected before routing`() {
        val cases = listOf(
            byteArrayOf(4, 1) to "did not use",
            byteArrayOf(5, 0) to "did not use",
            byteArrayOf(5, 9) to "did not use",
            byteArrayOf(5, 1, 2) to "no-auth",
            greeting + byteArrayOf(4, 1, 0, 1) to "invalid request header",
            greeting + byteArrayOf(5, 1, 1, 1) to "invalid request header",
            greeting + byteArrayOf(5, 1, 0, 2) to "unsupported SOCKS address",
            dns.copyOf().apply { this[10] = 8 } to "unexpected DNS destination",
            http.copyOf().apply { this[10] = 8 } to "unexpected HTTP destination",
            http.copyOf().apply { this[lastIndex] = 0 } to "unexpected HTTP destination",
            dns + ByteArray(InstalledDnsProbe.query.size) to "expected DNS query",
            http + headers.replace("GET", "PUT").toByteArray() to "expected marker",
            http + headers.replace("ozero.test", "other.test").toByteArray() to "expected marker",
        )
        for ((bytes, reason) in cases) {
            upstream().use { server ->
                exchange(server, bytes)
                val failure = assertThrows(ExecutionException::class.java) { server.awaitRequests() }
                assertTrue(failure.cause?.message.orEmpty().contains(reason), reason)
            }
        }
    }

    @Test
    fun `non-numeric and mapped destinations are rejected before proxy success`() {
        for (destination in listOf("localhost", "ozero.test", "ip:localhost", "::ffff:203.0.113.7")) {
            ControlledSocksUpstream(destination, 18_080, "marker", 1).use { server ->
                assertArrayEquals(byteArrayOf(5, 0), exchange(server, http))
                val failure = assertThrows(ExecutionException::class.java) { server.awaitRequests() }
                assertTrue(failure.cause is IllegalArgumentException)
                assertTrue(failure.cause?.message.orEmpty().contains("numeric destination address"))
            }
        }
    }

    @Test
    fun `idle disconnect and unsupported commands leave both expected requests available`() {
        val stages = mutableListOf<String>()
        ControlledSocksUpstream("203.0.113.7", 18_080, "marker", 1) {
            synchronized(stages) { stages.add(it) }
            throw IOException("log unavailable")
        }.use { server ->
            assertArrayEquals(byteArrayOf(5, 0), exchange(server, greeting))
            assertArrayEquals(
                byteArrayOf(5, 0, 5, 7, 0, 1, 127, 0, 0, 1, 0, 0),
                exchange(server, greeting + byteArrayOf(5, 3, 0, 1)),
            )
            assertTrue(exchange(server, http + headers.toByteArray()).decodeToString().endsWith("marker"))
            val reply = exchange(server, dns + InstalledDnsProbe.query)
            assertArrayEquals(InstalledDnsProbe.response, reply.copyOfRange(12, reply.size))
            server.awaitRequests()
        }
        assertTrue("client-idle-closed" in stages)
        assertTrue("socks-command-rejected" in stages)
    }

    @Test
    fun `duplicate HTTP or DNS cannot satisfy the remaining request quota`() {
        for (bytes in listOf(http + headers.toByteArray(), dns + InstalledDnsProbe.query)) {
            upstream().use { server ->
                assertTrue(exchange(server, bytes).size > 12)
                assertArrayEquals(byteArrayOf(5, 0), exchange(server, bytes.copyOf(http.size)))
                val failure = assertThrows(ExecutionException::class.java) { server.awaitRequests() }
                assertTrue(failure.cause?.message.orEmpty().contains("issued an unexpected"))
            }
        }
    }

    @Test
    fun `each address family must receive its own HTTP request`() {
        val ipv6 = greeting + byteArrayOf(5, 1, 0, 4) + InetAddress.getByName("2001:db8::7").address +
            byteArrayOf(0x46, 0xa0.toByte())
        val ipv4 = http
        for (frame in listOf(ipv4, ipv6)) {
            ControlledSocksUpstream("203.0.113.7", 18_080, "marker", 1, "2001:db8::7").use { server ->
                assertTrue(exchange(server, frame + headers.toByteArray()).decodeToString().endsWith("marker"))
                assertArrayEquals(byteArrayOf(5, 0), exchange(server, frame))
                val failure = assertThrows(ExecutionException::class.java) { server.awaitRequests() }
                assertTrue(failure.cause?.message.orEmpty().contains("issued an unexpected HTTP request"))
            }
        }
        ControlledSocksUpstream("203.0.113.7", 18_080, "marker", 1, "2001:db8::7").use { server ->
            for (frame in listOf(ipv4, ipv6)) {
                assertTrue(exchange(server, frame + headers.toByteArray()).decodeToString().endsWith("marker"))
            }
            val reply = exchange(server, dns + InstalledDnsProbe.query)
            assertArrayEquals(InstalledDnsProbe.response, reply.copyOfRange(12, reply.size))
            server.awaitRequests()
        }
    }

    @Test
    fun `reserved DNS cannot complete the smoke before its query is served`() {
        val reserved = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        ControlledSocksUpstream("203.0.113.7", 18_080, "marker", 1) { stage ->
            if (stage == "socks-connect-destination-verified" && first.compareAndSet(true, false)) {
                reserved.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }.use { server ->
            verifyReservedDns(server, reserved, release)
        }
    }

    private fun verifyReservedDns(server: ControlledSocksUpstream, reserved: CountDownLatch, release: CountDownLatch) {
        Socket(loopback, server.port).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write(dns)
            val completion = FutureTask<Unit> { server.awaitRequests() }
            val waiter = Thread(completion).apply { isDaemon = true }
            try {
                assertTrue(reserved.await(3, TimeUnit.SECONDS))
                assertTrue(exchange(server, http + headers.toByteArray()).decodeToString().endsWith("marker"))
                waiter.start()
                assertThrows(TimeoutException::class.java) { completion.get(200, TimeUnit.MILLISECONDS) }
            } finally {
                release.countDown()
            }
            assertEquals(12, client.getInputStream().readNBytes(12).size)
            client.getOutputStream().write(InstalledDnsProbe.query)
            assertArrayEquals(
                InstalledDnsProbe.response,
                client.getInputStream().readNBytes(InstalledDnsProbe.response.size),
            )
            completion.get(3, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `idle SOCKS timeout leaves HTTP and DNS quotas intact`() {
        val timedOut = CountDownLatch(1)
        ControlledSocksUpstream("203.0.113.7", 18_080, "marker", 1, clientTimeoutMillis = 1_000) {
            if (it == "client-idle-timeout") timedOut.countDown()
        }.use { server ->
            Socket(loopback, server.port).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(greeting)
                assertArrayEquals(byteArrayOf(5, 0), client.getInputStream().readNBytes(2))
                assertTrue(timedOut.await(5, TimeUnit.SECONDS))
                assertEquals(-1, client.getInputStream().read())
            }
            assertTrue(exchange(server, http + headers.toByteArray()).decodeToString().endsWith("marker"))
            val reply = exchange(server, dns + InstalledDnsProbe.query)
            assertArrayEquals(InstalledDnsProbe.response, reply.copyOfRange(12, reply.size))
            server.awaitRequests()
        }
    }

    @Test
    fun `closing the controlled upstream closes negotiated clients even when repeated`() {
        upstream().use { server ->
            Socket(loopback, server.port).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(greeting)
                assertArrayEquals(byteArrayOf(5, 0), client.getInputStream().readNBytes(2))
                server.close()
                assertEquals(-1, client.getInputStream().read())
            }
        }
    }

    private fun upstream() = ControlledSocksUpstream("203.0.113.7", 18_080, "marker", 1)

    private fun exchange(server: ControlledSocksUpstream, bytes: ByteArray) = Socket(loopback, server.port).use {
        it.soTimeout = 3_000
        it.getOutputStream().write(bytes)
        it.shutdownOutput()
        it.getInputStream().readBytes()
    }
}
