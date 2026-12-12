package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

class DesktopIpInfoProviderAddressMatrixTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("addressCases")
    fun `fetch validates address boundaries and optional metadata`(value: Any) = runBlocking {
        val case = value as AddressCase
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(case.body))
            server.start()

            val result = DesktopIpInfoProvider(endpoints = listOf(server.url("/ip").toString())).fetch()

            if (case.expected == null) {
                assertTrue(result.isFailure)
            } else {
                assertEquals(case.expected, result.getOrThrow())
            }
        }
    }

    private data class AddressCase(
        val name: String,
        val body: String,
        val expected: DesktopIpInfo?,
    ) {
        override fun toString(): String = name
    }

    companion object {
        @JvmStatic
        fun addressCases(): Stream<Any> = Stream.of<Any>(
            AddressCase(
                "accepts zero and maximum IPv4 octets with lowercase country code",
                """{"ip":"0.0.0.0","country_code":"gb"}""",
                DesktopIpInfo("0.0.0.0", null, "GB", null),
            ),
            AddressCase(
                "accepts maximum IPv4 octets and prefers country name",
                """{"ip":"255.255.255.255","country_name":"Primary","country":"Fallback","country_code":"uS"}""",
                DesktopIpInfo("255.255.255.255", "Primary", "US", null),
            ),
            AddressCase(
                "accepts compressed IPv6 and filters null metadata",
                """{"ip":"::1","country_name":"null","country":"  ","city":"null"}""",
                DesktopIpInfo("::1", null, null, null),
            ),
            AddressCase(
                "accepts full IPv6 with fallback country",
                """{"ip":"2001:db8:0:0:0:0:0:1","country":"Fallback","country_code":"Us"}""",
                DesktopIpInfo("2001:db8:0:0:0:0:0:1", "Fallback", "US", null),
            ),
            AddressCase("rejects an empty IPv4 octet", """{"ip":"192..2.1"}""", null),
            AddressCase("rejects an IPv4 octet above 255", """{"ip":"192.0.2.256"}""", null),
            AddressCase("rejects an IPv4 address with extra octets", """{"ip":"192.0.2.1.5"}""", null),
            AddressCase("rejects a negative IPv4 octet", """{"ip":"192.0.-1.1"}""", null),
            AddressCase(
                "rejects a non-address IPv6 string containing only allowed characters",
                """{"ip":"1::2::3"}""",
                null,
            ),
            AddressCase(
                "keeps a non two-letter country code absent",
                """{"ip":"198.51.100.10","country_code":"USA"}""",
                DesktopIpInfo("198.51.100.10", null, null, null),
            ),
        )
    }
}
