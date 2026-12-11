package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.Timeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DnsOverHttpsUpstreamResolverFailureMatrixTest {
    @Test
    fun `OkHttp DNS adapter fails closed when both address families have no answers`() {
        MockWebServer().use { server ->
            server.enqueue(noAnswerResponse(A_TYPE))
            server.enqueue(noAnswerResponse(AAAA_TYPE))
            server.start()

            val failure = assertThrows(UnknownHostException::class.java) {
                resolver(server).asOkHttpDns().lookup("proxy.example")
            }

            assertEquals("Secure upstream DNS returned no addresses", failure.message)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `OkHttp DNS adapter preserves upstream UnknownHostException`() {
        val expected = UnknownHostException("upstream unavailable")
        val client = client(Interceptor { throw expected })
        val server = MockWebServer()
        server.start()
        try {
            val actual = assertThrows(UnknownHostException::class.java) {
                DnsOverHttpsUpstreamResolver(client, server.url("/dns-query"), { QUERY_ID })
                    .asOkHttpDns().lookup("proxy.example")
            }

            assertEquals(expected.message, actual.message)
            assertEquals(expected, actual)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `OkHttp DNS adapter sanitizes malformed response failures`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/dns-message")
                    .setBody(Buffer().write(byteArrayOf(1, 2, 3))),
            )
            server.start()

            val failure = assertThrows(UnknownHostException::class.java) {
                resolver(server).asOkHttpDns().lookup("proxy.example")
            }

            assertEquals("Secure upstream DNS lookup failed", failure.message)
            assertInstanceOf(IllegalArgumentException::class.java, failure.cause)
        }
    }

    @Test
    fun `resolver rejects an OkHttp response without a body`() {
        val client = object : OkHttpClient() {
            override fun newCall(request: Request): Call = object : Call {
                override fun request(): Request = request
                override fun execute(): Response = Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .build()
                override fun enqueue(responseCallback: Callback) = error("not used")
                override fun cancel() = Unit
                override fun isExecuted(): Boolean = false
                override fun isCanceled(): Boolean = false
                override fun timeout(): Timeout = Timeout.NONE
                override fun clone(): Call = this
            }
        }

        val failure = assertThrows(IOException::class.java) {
            DnsOverHttpsUpstreamResolver(client, "https://resolver.example/dns-query".toHttpUrl(), { QUERY_ID })
                .lookup("proxy.example")
        }

        assertEquals("Secure upstream DNS response has no body", failure.message)
    }

    @Test
    fun `resolver enforces the bound while streaming a chunked response`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/dns-message")
                    .setChunkedBody(Buffer().write(ByteArray(MAX_RESPONSE_BYTES + 1)), 128),
            )
            server.start()

            val failure = assertThrows(IllegalArgumentException::class.java) {
                resolver(server).lookup("proxy.example")
            }

            assertEquals("Secure upstream DNS response exceeds the size limit", failure.message)
        }
    }

    @Test
    fun `resolver permits an unknown length chunked response at the exact limit`() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/dns-message")
                    .setChunkedBody(Buffer().write(exactLimitResponse()), 256),
            )
            server.enqueue(noAnswerResponse(AAAA_TYPE))
            server.start()

            assertTrue(resolver(server).lookup("proxy.example").isEmpty())
            assertEquals(2, server.requestCount)
        }
    }

    private fun resolver(server: MockWebServer): DnsOverHttpsUpstreamResolver =
        DnsOverHttpsUpstreamResolver(client(), server.url("/dns-query"), { QUERY_ID })

    private fun client(interceptor: Interceptor? = null): OkHttpClient = OkHttpClient.Builder()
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
        .apply { if (interceptor != null) addInterceptor(interceptor) }
        .build()

    private fun noAnswerResponse(type: Int): MockResponse {
        val query = DnsMessage.query("proxy.example", type, QUERY_ID)
        val questionEnd = questionEnd(query)
        val question = query.copyOfRange(DNS_HEADER_SIZE, questionEnd)
        val header = byteArrayOf(
            query[0], query[1],
            0x81.toByte(), 0x80.toByte(),
            0, 1,
            0, 0,
            0, 0,
            0, 0,
        )
        return MockResponse()
            .setHeader("Content-Type", "application/dns-message")
            .setBody(Buffer().write(header + question))
    }

    private fun exactLimitResponse(): ByteArray {
        val query = DnsMessage.query("proxy.example", A_TYPE, QUERY_ID)
        val questionEnd = questionEnd(query)
        val question = query.copyOfRange(DNS_HEADER_SIZE, questionEnd)
        val dataLength = MAX_RESPONSE_BYTES - DNS_HEADER_SIZE - question.size - 12
        val header = byteArrayOf(
            query[0], query[1],
            0x81.toByte(), 0x80.toByte(),
            0, 1,
            0, 0,
            0, 0,
            0, 1,
        )
        val additionalRecord = byteArrayOf(
            0xc0.toByte(), 0x0c,
            0, 16,
            0, 1,
            0, 0, 0, 0,
            (dataLength ushr 8).toByte(), dataLength.toByte(),
        ) + ByteArray(dataLength)
        return header + question + additionalRecord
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
