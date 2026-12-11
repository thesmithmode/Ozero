package ru.ozero.commondns

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class DohServiceUnavailableTest {
    @Test
    fun `inline HTTP failure preserves status for both address families`() = runBlocking(Dispatchers.IO) {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Unavailable")
                .body("offline".toResponseBody())
                .build()
        }.build()
        val resolver = DohResolver(client = client)
        val unavailable = DohResult.Failure("HTTP 503", 503)
        assertEquals(unavailable, resolver.resolve("example.com"))
        assertEquals(unavailable, resolver.resolveAAAA("example.com"))
    }
}
