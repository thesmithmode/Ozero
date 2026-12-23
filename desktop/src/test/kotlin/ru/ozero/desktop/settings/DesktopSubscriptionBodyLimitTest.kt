package ru.ozero.desktop.settings

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSubscriptionBodyLimitTest {
    @Test
    fun `declared oversized body is closed without reading`() {
        val body = SizedBody(declaredLength = LIMIT + 1, remaining = LIMIT + 1)
        val failure = refreshFailure(body)
        assertEquals("body_too_large", failure.errorCode)
        assertEquals(0, body.readCalls)
        assertTrue(body.closed)
    }

    @Test
    fun `unknown length body is bounded and closed when it exceeds the limit`() {
        val body = SizedBody(declaredLength = -1, remaining = LIMIT + 1)
        val failure = refreshFailure(body)
        assertEquals("body_too_large", failure.errorCode)
        assertTrue(body.readCalls > 0)
        assertTrue(body.closed)
    }

    private fun refreshFailure(body: ResponseBody): DesktopSubscriptionRefreshException {
        val transport = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                },
            )
            .build()
        val group = DesktopSubscriptionGroup(
            id = "test",
            name = "Test",
            url = "https://subscription.example/list",
        )
        return assertThrows(DesktopSubscriptionRefreshException::class.java) {
            DesktopSubscriptionClient(secureClient = transport).refresh(group)
        }
    }

    private class SizedBody(
        private val declaredLength: Long,
        private var remaining: Long,
    ) : ResponseBody() {
        var readCalls = 0
        var closed = false
        private val bytes = ByteArray(8192)
        private val buffered = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                readCalls++
                if (remaining == 0L) return -1
                val count = minOf(remaining, byteCount, bytes.size.toLong()).toInt()
                sink.write(bytes, 0, count)
                remaining -= count
                return count.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {
                closed = true
            }
        }.buffer()

        override fun contentType() = null
        override fun contentLength(): Long = declaredLength
        override fun source() = buffered
    }

    private companion object {
        const val LIMIT = 8L * 1024 * 1024
    }
}
