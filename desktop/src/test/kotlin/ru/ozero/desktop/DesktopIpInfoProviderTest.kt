package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopIpInfoProviderTest {
    @Test
    fun `fetch returns public address and location from the probe response`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"ip":"203.0.113.8","country_name":"Example Country","country_code":"xy","city":"Sample"}""",
                ),
            )
            server.start()

            val result = DesktopIpInfoProvider(endpoints = listOf(server.url("/json").toString())).fetch()

            assertEquals(
                DesktopIpInfo("203.0.113.8", "Example Country", "XY", "Sample"),
                result.getOrThrow(),
            )
            val request = server.takeRequest()
            assertEquals("application/json", request.getHeader("Accept"))
        }
    }

    @Test
    fun `fetch tries fallback endpoint when first response is unusable`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"ip":"2001:db8::8","country_code":"US"}"""))
            server.start()

            val paths = listOf("/first", "/second").map { server.url(it).toString() }
            val result = DesktopIpInfoProvider(endpoints = paths).fetch()

            assertEquals("2001:db8::8", result.getOrThrow().ip)
            assertEquals(listOf("/first", "/second"), listOf(server.takeRequest().path, server.takeRequest().path))
        }
    }

    @Test
    fun `fetch rejects invalid IP metadata response`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ip":"not-an-address"}"""))
            server.start()

            val result = DesktopIpInfoProvider(endpoints = listOf(server.url("/json").toString())).fetch()

            assertTrue(result.isFailure)
            assertFalse(result.exceptionOrNull()?.message.isNullOrBlank())
        }
    }

    @Test
    fun `fetch rejects malformed JSON absent address and invalid IPv4 or IPv6`() = runBlocking {
        MockWebServer().use { server ->
            listOf(
                "not json",
                "{}",
                """{"ip":"256.1.1.1"}""",
                """{"ip":"2001:db8::gg"}""",
            ).forEach { body -> server.enqueue(MockResponse().setBody(body)) }
            server.start()
            val endpoints = (1..4).map { server.url("/probe/$it").toString() }

            val result = DesktopIpInfoProvider(endpoints = endpoints).fetch()

            assertTrue(result.isFailure)
            assertEquals((1..4).map { "/probe/$it" }, (1..4).map { server.takeRequest().path })
        }
    }

    @Test
    fun `fetch falls back after oversized response and accepts documented metadata fallbacks`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("x".repeat(17_000)))
            server.enqueue(
                MockResponse().setBody(
                    """
                        {
                          "ip": "192.0.2.10",
                          "country_name": " ",
                          "country": "Fallback",
                          "country_code": "A1",
                          "city": "null"
                        }
                    """.trimIndent(),
                ),
            )
            server.start()
            val endpoints = listOf(server.url("/large").toString(), server.url("/fallback").toString())

            val result = DesktopIpInfoProvider(endpoints = endpoints).fetch().getOrThrow()

            assertEquals(DesktopIpInfo("192.0.2.10", "Fallback", null, null), result)
            assertEquals(listOf("/large", "/fallback"), listOf(server.takeRequest().path, server.takeRequest().path))
        }
    }

    @Test
    fun `fetch without configured endpoints returns the fixed failure`() = runBlocking {
        val result = DesktopIpInfoProvider(endpoints = emptyList()).fetch()

        assertTrue(result.isFailure)
        assertEquals("No IP information endpoint succeeded", result.exceptionOrNull()?.message)
        assertNull(result.getOrNull())
    }

    @Test
    fun `a stalled primary does not consume the entire metadata budget`() = runBlocking {
        val cancelled = CountDownLatch(1)
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: okhttp3.Call) {
                cancelled.countDown()
            }
        }).build()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("""{"ip":"203.0.113.8"}"""))
            server.start()
            val urls = listOf("/primary", "/fallback").map { server.url(it).toString() }
            val fetched = withTimeout(5_000) { DesktopIpInfoProvider(client, urls).fetch() }
            assertEquals("203.0.113.8", fetched.getOrThrow().ip)
            assertEquals(0L, cancelled.count)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `cancelling fetch cancels the active HTTP call`() = runBlocking {
        val callCancelled = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .eventListener(
                object : EventListener() {
                    override fun callFailed(call: okhttp3.Call, ioe: IOException) {
                        if (call.isCanceled()) callCancelled.countDown()
                    }
                },
            )
            .build()

        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.start()
            val fetch = launch {
                DesktopIpInfoProvider(client, listOf(server.url("/json").toString())).fetch()
            }

            val request = withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) }
            assertTrue(request != null)
            fetch.cancelAndJoin()

            assertTrue(withContext(Dispatchers.IO) { callCancelled.await(3, TimeUnit.SECONDS) })
        }
    }
}
