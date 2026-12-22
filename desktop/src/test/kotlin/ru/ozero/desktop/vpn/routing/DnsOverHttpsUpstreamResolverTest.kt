package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.telegramWssDns

class DnsOverHttpsUpstreamResolverTest {
    @Test
    fun `IPv4 only lookup requests A records and has no IPv6 bootstrap addresses`() {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher { query, type ->
                validResponse(query, type, byteArrayOf(192.toByte(), 0, 2, 19))
            }
            server.start()

            val addresses = resolver(server).lookupIpv4("proxy.example", UpstreamDnsCancellation())

            assertEquals(listOf("192.0.2.19"), addresses.map(InetAddress::getHostAddress))
            assertEquals(A_TYPE, queryType(server.takeRequest().body.readByteArray()))
            assertEquals(1, server.requestCount)
        }
        val bootstrap = DnsOverHttpsUpstreamResolver.createPinnedClient(ipv4Only = true)
        assertEquals(
            setOf("1.1.1.1", "1.0.0.1"),
            bootstrap.dns.lookup("cloudflare-dns.com").map { it.hostAddress }.toSet(),
        )
    }

    @Test
    fun `IPv4 only OkHttp adapter requests only A records`() {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher { query, type ->
                validResponse(query, type, byteArrayOf(192.toByte(), 0, 2, 19))
            }
            server.start()
            val addresses = resolver(server).asOkHttpDns(ipv6Enabled = false).lookup("proxy.example")
            assertEquals(listOf("192.0.2.19"), addresses.map(InetAddress::getHostAddress))
            assertEquals(A_TYPE, queryType(server.takeRequest().body.readByteArray()))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `Telegram DNS queries only IPv4 over the injected resolver`() {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher { query, type ->
                validResponse(query, type, byteArrayOf(192.toByte(), 0, 2, 19))
            }
            server.start()
            val addresses = telegramWssDns(resolver(server)).lookup("telegram.example")
            assertEquals(listOf("192.0.2.19"), addresses.map(InetAddress::getHostAddress))
            assertEquals(A_TYPE, queryType(server.takeRequest().body.readByteArray()))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `resolves ipv4 and ipv6 over HTTPS DNS messages`() {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher { query, type ->
                val address = if (type == A_TYPE) {
                    byteArrayOf(192.toByte(), 0, 2, 19)
                } else {
                    InetAddress.getByName("2001:db8::19").address
                }
                validResponse(query, type, address)
            }
            server.start()

            val addresses = resolver(server).lookup("proxy.example")

            assertEquals(
                setOf("192.0.2.19", "2001:db8:0:0:0:0:0:19"),
                addresses.map(InetAddress::getHostAddress).toSet(),
            )
            val requests = listOf(server.takeRequest(), server.takeRequest())
            assertEquals(listOf("POST", "POST"), requests.map { it.method })
            assertEquals(listOf(A_TYPE, AAAA_TYPE), requests.map { queryType(it.body.readByteArray()) })
            requests.forEach { request ->
                assertEquals("application/dns-message", request.getHeader("Accept"))
                assertEquals("application/dns-message", request.getHeader("Content-Type"))
            }
        }
    }

    @Test
    fun `OkHttp DNS adapter resolves through the injected DoH endpoint`() {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher { query, type ->
                val address = if (type == A_TYPE) {
                    byteArrayOf(198.toByte(), 51, 100, 8)
                } else {
                    InetAddress.getByAddress(
                        byteArrayOf(
                            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                            0, 0, 0, 0, 0, 0, 0, 8,
                        ),
                    ).address
                }
                validResponse(query, type, address)
            }
            server.start()

            val addresses = resolver(server).asOkHttpDns().lookup("telegram.example")

            assertEquals(2, addresses.size)
            assertEquals(2, server.requestCount)
            assertEquals(
                setOf("198.51.100.8", "2001:db8:0:0:0:0:0:8"),
                addresses.map(InetAddress::getHostAddress).toSet(),
            )
        }
    }

    @Test
    fun `cancels outstanding HTTPS DNS calls when batch deadline expires`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/dns-message")
                    .setBody(Buffer().write(ByteArray(DNS_HEADER_SIZE)))
                    .setBodyDelay(2, TimeUnit.SECONDS),
            )
            server.start()
            val resolver = resolver(server)
            val cancellation = UpstreamDnsCancellation()
            val lookup = CompletableFuture.supplyAsync { resolver.lookup("slow.example", cancellation) }

            server.takeRequest()
            cancellation.cancel()

            assertThrows(java.util.concurrent.ExecutionException::class.java) {
                lookup.get(1, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun `follows a validated cname chain to its address records`() {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher { query, type ->
                val address = if (type == A_TYPE) {
                    byteArrayOf(192.toByte(), 0, 2, 20)
                } else {
                    InetAddress.getByAddress(
                        byteArrayOf(
                            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                            0, 0, 0, 0, 0, 0, 0, 20,
                        ),
                    ).address
                }
                cnameResponse(query, type, address)
            }
            server.start()

            val addresses = resolver(server).lookup("proxy.example")

            assertEquals(2, addresses.size)
            assertEquals(
                setOf("192.0.2.20", "2001:db8:0:0:0:0:0:14"),
                addresses.map { it.hostAddress }.toSet(),
            )
        }
    }

    @Test
    fun `rejects dns errors and mismatched question records`() {
        assertResolverRejects { query, _ ->
            validResponse(query, A_TYPE, byteArrayOf(192.toByte(), 0, 2, 19), flags = 0x8183)
        }
        assertResolverRejects { query, _ ->
            val response = validResponse(query, A_TYPE, byteArrayOf(192.toByte(), 0, 2, 19))
            val questionStart = DNS_HEADER_SIZE
            response[questionStart + 1] = 'x'.code.toByte()
            response
        }
    }

    @Test
    fun `rejects malformed address records truncated messages and oversized bodies`() {
        assertResolverRejects { query, _ -> validResponse(query, A_TYPE, byteArrayOf(192.toByte(), 0, 2)) }
        assertResolverRejects { _, _ -> byteArrayOf(1, 2, 3) }
        assertResolverRejects { _, _ -> ByteArray(MAX_RESPONSE_BYTES + 1) }
    }

    @Test
    fun `rejects HTTP errors and unexpected content types`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
            server.start()
            assertThrows(IllegalArgumentException::class.java) {
                resolver(server).lookup("proxy.example")
            }
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("not dns"))
            server.start()
            assertThrows(IllegalArgumentException::class.java) {
                resolver(server).lookup("proxy.example")
            }
        }
    }

    @Test
    fun `rejects names that cannot be encoded as DNS labels`() {
        val query = DnsMessage.query("proxy.example", A_TYPE, QUERY_ID)
        assertEquals(QUERY_ID, DnsMessage.id(query))
        assertThrows(IllegalArgumentException::class.java) {
            DnsMessage.query("bad label.example", A_TYPE, QUERY_ID)
        }
    }

    @Test
    fun `production DNS bootstrap uses only the pinned DoH hostname`() {
        val client = DnsOverHttpsUpstreamResolver.createPinnedClient()

        assertEquals(
            setOf(
                "1.1.1.1",
                "1.0.0.1",
                "2606:4700:4700:0:0:0:0:1111",
                "2606:4700:4700:0:0:0:0:1001",
            ),
            client.dns.lookup("cloudflare-dns.com").map { it.hostAddress }.toSet(),
        )
        assertEquals(2500, client.connectTimeoutMillis)
        assertEquals(2500, client.readTimeoutMillis)
        assertEquals(6000, client.callTimeoutMillis)
        assertThrows(UnknownHostException::class.java) {
            client.dns.lookup("unexpected.example")
        }
    }

    private fun assertResolverRejects(responseBytes: (ByteArray, Int) -> ByteArray) {
        MockWebServer().use { server ->
            server.dispatcher = dnsDispatcher(responseBytes)
            server.start()
            assertThrows(IllegalArgumentException::class.java) {
                resolver(server).lookup("proxy.example")
            }
        }
    }

    private fun resolver(server: MockWebServer): DnsOverHttpsUpstreamResolver {
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (!hostname.equals("localhost", ignoreCase = true)) throw UnknownHostException()
                    return listOf(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)))
                }
            })
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
        return DnsOverHttpsUpstreamResolver(client, server.url("/dns-query"), { QUERY_ID })
    }

    private fun dnsDispatcher(response: (ByteArray, Int) -> ByteArray) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val query = request.body.clone().readByteArray()
            val type = queryType(query)
            return MockResponse()
                .setHeader("Content-Type", "application/dns-message")
                .setBody(Buffer().write(response(query, type)))
        }
    }

    private fun validResponse(query: ByteArray, type: Int, address: ByteArray, flags: Int = 0x8180): ByteArray {
        val questionEnd = questionEnd(query)
        val question = query.copyOfRange(DNS_HEADER_SIZE, questionEnd)
        val answer = byteArrayOf(
            0xc0.toByte(), 0x0c,
            (type ushr 8).toByte(), type.toByte(),
            0, 1,
            0, 0, 0, 60,
            (address.size ushr 8).toByte(), address.size.toByte(),
        ) + address
        val header = byteArrayOf(
            query[0], query[1],
            (flags ushr 8).toByte(), flags.toByte(),
            0, 1,
            0, 1,
            0, 0,
            0, 0,
        )
        return header + question + answer
    }

    private fun cnameResponse(query: ByteArray, type: Int, address: ByteArray): ByteArray {
        val questionEnd = questionEnd(query)
        val question = query.copyOfRange(DNS_HEADER_SIZE, questionEnd)
        val targetName = encodedName("edge.example")
        val cnameRdataOffset = DNS_HEADER_SIZE + question.size + 12
        val cnameAnswer = byteArrayOf(
            0xc0.toByte(), 0x0c,
            0, 5,
            0, 1,
            0, 0, 0, 60,
            (targetName.size ushr 8).toByte(), targetName.size.toByte(),
        ) + targetName
        val addressAnswer = byteArrayOf(
            (0xc0 or (cnameRdataOffset ushr 8)).toByte(), cnameRdataOffset.toByte(),
            (type ushr 8).toByte(), type.toByte(),
            0, 1,
            0, 0, 0, 60,
            (address.size ushr 8).toByte(), address.size.toByte(),
        ) + address
        val header = byteArrayOf(
            query[0], query[1],
            0x81.toByte(), 0x80.toByte(),
            0, 1,
            0, 2,
            0, 0,
            0, 0,
        )
        return header + question + cnameAnswer + addressAnswer
    }

    private fun encodedName(name: String): ByteArray = buildList<Byte> {
        name.split('.').forEach { label ->
            add(label.length.toByte())
            label.toByteArray(Charsets.US_ASCII).forEach { add(it) }
        }
        add(0)
    }.toByteArray()

    private fun queryType(query: ByteArray): Int {
        val end = questionEnd(query)
        return ((query[end - 4].toInt() and 0xff) shl 8) or (query[end - 3].toInt() and 0xff)
    }

    private fun questionEnd(query: ByteArray): Int {
        var offset = DNS_HEADER_SIZE
        while (true) {
            val length = query[offset].toInt() and 0xff
            if (length == 0) return offset + 5
            offset += length + 1
        }
    }

    private companion object {
        const val QUERY_ID = 0x4f5a
        const val DNS_HEADER_SIZE = 12
        const val A_TYPE = 1
        const val AAAA_TYPE = 28
        const val MAX_RESPONSE_BYTES = 4096
    }
}
