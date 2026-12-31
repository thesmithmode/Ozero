package ru.ozero.commonnet

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class OkHttpIpInfoProviderJsonTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: OkHttpIpInfoProvider

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        provider = OkHttpIpInfoProvider(endpoint = server.url("/json/").toString())
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun decodesJsonEscapesInLocationNames() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"ip":"203.0.113.1","city":"M\u00fcnchen","country_name":"Country \"North\""}""",
            ),
        )

        val info = provider.fetch().getOrThrow()
        assertEquals("München", info.city)
        assertEquals("Country \"North\"", info.country)
    }

    @Test
    fun missingTopLevelIpFallsBackInsteadOfReadingNestedMetadata() = runTest {
        server.enqueue(MockResponse().setBody("""{"metadata":{"ip":"192.0.2.5"}}"""))
        server.enqueue(MockResponse().setBody("""{"ip":"203.0.113.1","city":"Berlin"}"""))
        val provider = OkHttpIpInfoProvider(
            endpoints = listOf(server.url("/primary").toString(), server.url("/fallback").toString()),
        )

        val info = provider.fetch().getOrThrow()
        assertEquals("203.0.113.1", info.ip)
        assertEquals("Berlin", info.city)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun rejectsNonJsonSuffixAfterValidObject() {
        val result = runCatching { parse("""{"ip":"203.0.113.1"} not-json""", 42L) }

        assertIs<IOException>(result.exceptionOrNull())
    }

    @Test
    fun rejectsNonObjectJsonAndNonStringIp() {
        for (payload in listOf("""[{"ip":"203.0.113.1"}]""", """{"ip":203}""")) {
            assertIs<IOException>(runCatching { parse(payload, 42L) }.exceptionOrNull())
        }
    }

    @Test
    fun ignoresNonStringLocationFieldsAndUsesStringFallbacks() {
        val info = parse(
            """{"ip":"203.0.113.1","country_name":42,"country":"Germany",
                |"country_code":false,"country_iso":"DE","city":{"name":"Berlin"}}
            """.trimMargin(),
            42L,
        )

        assertEquals("Germany", info.country)
        assertEquals("DE", info.countryCode)
        assertNull(info.city)
    }
}
