package ru.ozero.commonnet

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IpInfoProviderCoverageMatrixTest {

    @Test
    fun `incomplete or invalid socks arguments preserve direct connectivity`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val provider = OkHttpIpInfoProvider(
                client = OkHttpClient(),
                endpoint = server.url("/direct").toString(),
            )
            val arguments = listOf(
                null to 1080,
                "127.0.0.1" to null,
                "127.0.0.1" to -1,
            )

            arguments.forEachIndexed { index, (host, port) ->
                server.enqueue(MockResponse().setBody("""{"ip":"192.0.2.${index + 1}"}"""))
                assertEquals("192.0.2.${index + 1}", provider.fetchVia(host, port).getOrThrow().ip)
                assertEquals("/direct", server.takeRequest().path)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `blank preferred country properties fall through to legacy values`() {
        val info = parse(
            """{"ip":"198.51.100.2","country_name":"   ","country":"Fallback","country_code":"  ","country_iso":"FB"}""",
            fetchedAtMs = 9L,
        )

        assertEquals("Fallback", info.country)
        assertEquals("FB", info.countryCode)
        assertNull(info.city)
    }

    @Test
    fun `successful response without body is handled as an empty payload`() = runTest {
        val response = mockk<Response>()
        every { response.isSuccessful } returns true
        every { response.body } returns null
        every { response.close() } returns Unit
        val call = mockk<Call>()
        every { call.execute() } returns response
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns call
        val provider = OkHttpIpInfoProvider(client = client, endpoint = "https://example.org/empty")

        assertEquals("empty body", provider.fetch().exceptionOrNull()?.message)
    }

    @Test
    fun `http 204 is handled as an empty payload`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(204))
            val client = OkHttpClient()
            val provider = OkHttpIpInfoProvider(
                client = client,
                endpoint = server.url("/empty").toString(),
            )

            val result = provider.fetch()

            assertEquals("empty body", result.exceptionOrNull()?.message)
        } finally {
            server.shutdown()
        }
    }
}
