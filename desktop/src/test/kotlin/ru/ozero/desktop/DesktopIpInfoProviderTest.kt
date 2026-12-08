package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    fun `fetch rejects non address response instead of marking tunnel verified`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ip":"not-an-address"}"""))
            server.start()

            val result = DesktopIpInfoProvider(endpoints = listOf(server.url("/json").toString())).fetch()

            assertTrue(result.isFailure)
            assertFalse(result.exceptionOrNull()?.message.isNullOrBlank())
        }
    }
}
