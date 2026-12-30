package ru.ozero.singboxsubscription.parser

import java.io.IOException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CyberportalHttpTest {
    @Test
    fun `only approved URL is fetched and errors and oversized responses fail`() = runBlocking {
        val url = "https://example.test/catalog"
        val calls = mutableListOf<String>()
        var status = 200
        var content = "catalog"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture").body(content.toResponseBody()).build()
        }.build()
        val http = CyberportalHttp(client, url)
        assertFailsWith<IllegalArgumentException> { http.get(URI("https://example.test/other"), true) }
        assertFailsWith<IllegalArgumentException> { http.get(URI(url), false) }
        assertEquals("catalog", http.get(URI(url), true))
        status = 302
        assertFailsWith<IOException> { http.get(URI(url), true) }
        status = 200
        content = "x".repeat(262145)
        assertFailsWith<IOException> { http.get(URI(url), true) }
        assertEquals(List(3) { url }, calls)
    }

    @Test
    fun `cancellation cancels the active call while response is being read`() = runBlocking {
        val url = "https://example.test/catalog"
        val reading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.complete(Unit)
                    release.countDown()
                }
            })
            .addInterceptor { chain ->
                val source = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        reading.complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        throw IOException("cancelled")
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() {
                        closed.complete(Unit)
                    }
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("fixture").body(source.buffer().asResponseBody()).build()
            }.build()
        val job = launch { CyberportalHttp(client, url).get(URI(url), true) }
        withTimeout(5000) { reading.await() }
        job.cancelAndJoin()
        withTimeout(5000) { cancelled.await() }
        withTimeout(5000) { closed.await() }
    }
}
