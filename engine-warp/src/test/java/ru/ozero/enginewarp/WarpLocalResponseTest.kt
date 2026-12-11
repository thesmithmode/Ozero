package ru.ozero.enginewarp

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Test
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WarpLocalResponseTest {
    private val engine = EngineWarp(mockk(), mockk(), mockk(), { "test" })

    @Test
    fun unknownLengthDnsResponsesRespectTheReadLimitAndRejectUnusableAnswers() {
        val lookup = EngineWarp::class.java.getDeclaredMethod(
            "resolveViaDoH", String::class.java, String::class.java,
        ).apply { isAccessible = true }
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            fun resolve(body: String): String? {
                server.enqueue(MockResponse().setChunkedBody(body, 1024))
                return lookup.invoke(engine, "test.invalid", server.url("/dns-query").toString()) as String?
            }
            val answer = """{"Answer":[{"data":"192.0.2.5"}]}"""
            assertEquals("192.0.2.5", resolve(answer.padEnd(EngineWarp.DOH_MAX_RESPONSE_BYTES)))
            assertNull(resolve(answer.padEnd(EngineWarp.DOH_MAX_RESPONSE_BYTES + 1)))
            assertNull(resolve("""{"Answer":[{"data":"unavailable"}]}"""))
            assertNull(lookup.invoke(engine, "test.invalid", "not a URL"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun httpClientReleasesConnectionOnBodylessErrorThenAcceptsNextRequest() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getLoopbackAddress(), 0)
            server.enqueue(MockResponse().setResponseCode(404).setHeader("Content-Length", 0))
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client = HttpUrlConnectionClient()
            val url = server.url("/register").toString()

            val missing = client.postJson(url, "{}", "test")
            assertEquals("HTTP 404: ", missing.exceptionOrNull()?.message)
            assertEquals("ok", client.postJson(url, "{}", "test").getOrThrow())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun localEndpointProbeDistinguishesOpenPortAndMalformedCandidates() = runBlocking {
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            val good = "127.0.0.1:${listener.localPort}"
            val results = WarpEndpointProber().probe(listOf("bad", good, "127.0.0.1:70000"))
            assertEquals(good, results.first().endpoint)
            assertTrue(results.first().rttMs < Long.MAX_VALUE)
            assertTrue(results.drop(1).all { it.rttMs == Long.MAX_VALUE })
        }
    }
}
