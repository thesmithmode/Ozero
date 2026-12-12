package ru.ozero.commonnet

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class IpInfoRetryBoundaryTest {
    @Test
    fun `cancellation stops fallback and the next fetch retains its last failure`() = runBlocking {
        val paths = mutableListOf<String>()
        val cancellation = CancellationException("session ended")
        val outage = IOException("last endpoint unavailable")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            paths.add(path)
            if (paths.size == 2) throw cancellation
            if (path == "/last") throw outage
            throw IOException("temporary error")
        }.build()
        val endpoints = listOf("/first", "/second", "/last")
        val provider = OkHttpIpInfoProvider(client, endpoints.map { "https://test.invalid$it" })
        assertSame(cancellation, assertFailsWith<CancellationException> { provider.fetch() })
        assertEquals(endpoints.take(2), paths)
        assertSame(outage, provider.fetch().exceptionOrNull())
        assertEquals(endpoints.take(2) + endpoints, paths)
    }
}
