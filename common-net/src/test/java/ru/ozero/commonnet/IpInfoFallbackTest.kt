package ru.ozero.commonnet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IpInfoFallbackTest {
    @Test
    fun `inline transport retries failed endpoint and ignores blank primary fields`() = runBlocking(Dispatchers.IO) {
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths.add(request.url.encodedPath)
            val success = request.url.encodedPath == "/second"
            val json =
                """{"ip":"192.0.2.3","country_name":" ","country":"France","country_code":"","country_iso":"FR"}"""
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (success) 200 else 503)
                .message(if (success) "OK" else "Unavailable")
                .body((if (success) json else "").toResponseBody())
                .build()
        }.build()
        val endpoints = listOf("https://test.invalid/first", "https://test.invalid/second")
        val provider = OkHttpIpInfoProvider(client, endpoints) { 17L }
        val expected = IpInfo("192.0.2.3", "France", "FR", null, 17L)
        assertEquals(expected, provider.fetch().getOrThrow())
        assertEquals(expected, provider.fetchVia("127.0.0.1", 1080).getOrThrow())
        assertEquals(expected, provider.fetchViaSocketFactory(client.socketFactory).getOrThrow())
        assertEquals(List(3) { listOf("/first", "/second") }.flatten(), paths)
    }

    @Test
    fun `malformed endpoint reports configuration error before opening socket`() = runBlocking(Dispatchers.IO) {
        val result = OkHttpIpInfoProvider(endpoint = "invalid").fetch()
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `code above latin uppercase range is invalid`() {
        assertEquals("🏳", CountryFlag.emoji("A["))
    }

    @Test
    fun missingOptionalFieldsAndWhitespaceOnlyCapturesFallBackIndependently() {
        val payload = """{"ip":"192.0.2.5","country_name":null,"country":"  ","country_iso":" gb ","city":""}"""
        val info = parse(payload, 42L)
        assertEquals(IpInfo("192.0.2.5", null, " gb ", null, 42L), info)
        assertEquals("🇬🇧", CountryFlag.emoji(info.countryCode))
        assertEquals("🏳", CountryFlag.emoji(parse("""{"ip":"192.0.2.6","country_code":null}""", 43L).countryCode))
    }

    @Test
    fun successfulRetryStopsBeforeAnInvalidEndpointAndDoesNotMaskTheNextFailure() = runBlocking {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val json = if (++requests == 1) """{"ip":"192.0.2.7"}""" else """{"ip":null}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(json.toResponseBody()).build()
        }.build()
        val provider = OkHttpIpInfoProvider(client, listOf("invalid", "https://example.invalid/ip", "invalid")) { 8L }
        assertEquals(IpInfo("192.0.2.7", null, null, null, 8L), provider.fetch().getOrThrow())
        assertTrue(provider.fetch().exceptionOrNull() is IllegalArgumentException)
        assertEquals(2, requests)
    }
}
