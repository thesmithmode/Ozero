package ru.ozero.commondns

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class DohResolverCoverageMatrixTest {
    private lateinit var server: MockWebServer
    private lateinit var resolver: DohResolver

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        resolver = DohResolver(endpoint = server.url("/dns-query").toString())
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `AAAA query succeeds with an IPv6 answer`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(dnsResponse(28, IPV6_ANSWER))))

        val result = resolver.resolveAAAA("example.com")

        assertEquals(DohResult.Ok(listOf("2001:db8:0:0:0:0:0:1")), result)
        assertEquals("application/dns-message", server.takeRequest().getHeader("Accept"))
    }

    @Test
    fun `AAAA query with no matching records returns a failure`() = runTest {
        server.enqueue(MockResponse().setBody(Buffer().write(dnsResponse(28, byteArrayOf()))))

        assertEquals(DohResult.Failure("нет записей"), resolver.resolveAAAA("example.com"))
    }

    @Test
    fun `invalid hostname fails before making an HTTP request`() = runTest {
        val result = resolver.resolveAAAA("")

        assertEquals(DohResult.Failure("invalid hostname"), result)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `HTTP response timeout is surfaced as a DNS failure`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val shortTimeoutResolver = DohResolver(
            endpoint = server.url("/dns-query").toString(),
            timeoutMs = 250L,
        )

        val result = shortTimeoutResolver.resolve("example.com")

        assertIs<DohResult.Failure>(result)
    }

    @Test
    fun `default OkHttp client applies the requested connect and call timeouts`() {
        val client = DohResolver.defaultClient(timeoutMs = 321L)

        assertEquals(321, client.connectTimeoutMillis)
        assertEquals(321, client.callTimeoutMillis)
    }

    @Test
    fun rejectedLabelsDoNotConsumeResponsesOrChangeTheNextQueryFamily() = runTest {
        val ipv4 = byteArrayOf(192.toByte(), 0, 2, 4)
        server.enqueue(MockResponse().setBody(Buffer().write(dnsResponse(28, IPV6_ANSWER))))
        server.enqueue(MockResponse().setBody(Buffer().write(dnsResponse(1, ipv4))))
        val oversized = "a".repeat(64) + ".example"
        val invalid = DohResult.Failure("invalid hostname")

        assertEquals(invalid, resolver.resolve(oversized))
        assertEquals(DohResult.Ok(listOf("2001:db8:0:0:0:0:0:1")), resolver.resolveAAAA("example.com"))
        assertEquals(invalid, resolver.resolveAAAA(oversized))
        assertEquals(DohResult.Ok(listOf("192.0.2.4")), resolver.resolve("example.com"))

        assertEquals(2, server.requestCount)
        for (type in listOf(28, 1)) {
            val query = server.takeRequest().body.readByteArray()
            assertEquals(listOf(0, type, 0, 1), query.takeLast(4).map(Byte::toInt))
        }
    }

    private fun dnsResponse(qtype: Int, rdata: ByteArray): ByteArray = buildList<Byte> {
        val answerCount = if (rdata.isEmpty()) 0 else 1
        addAll(
            byteArrayOf(
                0x12, 0x34, 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, answerCount.toByte(), 0, 0, 0, 0,
            ).toList(),
        )
        add(7)
        addAll("example".encodeToByteArray().toList())
        add(3)
        addAll("com".encodeToByteArray().toList())
        add(0)
        add((qtype ushr 8).toByte())
        add(qtype.toByte())
        add(0)
        add(1)
        if (rdata.isNotEmpty()) {
            add(0xC0.toByte())
            add(0x0C)
            add((qtype ushr 8).toByte())
            add(qtype.toByte())
            add(0)
            add(1)
            add(0)
            add(0)
            add(0)
            add(60)
            add((rdata.size ushr 8).toByte())
            add(rdata.size.toByte())
            addAll(rdata.toList())
        }
    }.toByteArray()

    private companion object {
        val IPV6_ANSWER = byteArrayOf(
            0x20, 0x01, 0x0d, 0xb8.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1,
        )
    }
}
