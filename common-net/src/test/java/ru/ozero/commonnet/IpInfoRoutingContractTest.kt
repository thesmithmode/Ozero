package ru.ozero.commonnet

import java.io.IOException
import javax.net.SocketFactory
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class IpInfoRoutingContractTest {
    @Test
    fun providersWithoutRoutingOverridesPreserveOriginalFailureAndFreshResults() = runBlocking {
        val error = IOException("offline")
        val info = IpInfo("2001:db8::1", null, null, null, 2)
        var calls = 0
        val provider = object : IpInfoProvider {
            override suspend fun fetch(): Result<IpInfo> =
                if (++calls % 2 == 1) Result.failure(error) else Result.success(info)
        }
        assertSame(error, provider.fetchVia(null, null).exceptionOrNull())
        assertSame(info, provider.fetchVia("127.0.0.1", 1080).getOrThrow())
        assertSame(error, provider.fetchViaSocketFactory(SocketFactory.getDefault()).exceptionOrNull())
        assertSame(info, provider.fetchViaSocketFactory(null).getOrThrow())
        assertEquals(4, calls)
    }

    @Test
    fun blankIpAndEmptyBodyAreRetriedWithoutLosingIndependentLocationFallbacks() = runBlocking {
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            val body = when (path) {
                "/empty" -> " \n"
                "/missing" -> """{"ip":"   ","city":"stale"}"""
                "/valid" -> """{"ip":"2001:db8::2","country_name":"DE","country_code":"","country_iso":"de"}"""
                else -> error("unexpected retry")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val endpoints = listOf("empty", "missing", "valid", "unused").map { "https://example.invalid/$it" }
        var time = 0L
        val provider = OkHttpIpInfoProvider(client, endpoints) { ++time }
        for (port in listOf(1, 65535)) {
            val result = provider.fetchVia("127.0.0.1", port).getOrThrow()
            assertEquals(IpInfo("2001:db8::2", "DE", "de", null, if (port == 1) 2L else 4L), result)
            assertEquals("🇩🇪", CountryFlag.emoji(result.countryCode))
        }
        assertEquals(List(2) { listOf("/empty", "/missing", "/valid") }.flatten(), paths)
    }
}
