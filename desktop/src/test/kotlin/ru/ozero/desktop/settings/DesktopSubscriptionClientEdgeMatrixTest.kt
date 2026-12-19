package ru.ozero.desktop.settings

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSubscriptionClientEdgeMatrixTest {
    @Test
    fun `unexpected response body read failure is converted to a safe no profiles result`() {
        val client = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(request, FailingReadBody())
            },
        )

        val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
            client.refresh(group())
        }

        assertEquals("no_profiles", failure.errorCode)
        assertEquals("Subscription response could not be read.", failure.message)
        assertTrue(failure.cause is IllegalStateException)
        assertFalse(failure.message.orEmpty().contains("private detail"))
    }

    @Test
    fun `quota addition overflow saturates usage and remaining quota at safe values`() {
        val client = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(
                    request,
                    body = validBundle().toResponseBody(),
                    headers = mapOf(
                        "Subscription-Userinfo" to
                            "upload=9223372036854775807; download=1; total=100; expire=77",
                    ),
                )
            },
        )

        val updated = client.refresh(
            group().copy(bytesUsed = 7, bytesRemaining = 9, expiryDate = 11),
            now = 42,
        )

        assertEquals(Long.MAX_VALUE, updated.bytesUsed)
        assertEquals(0L, updated.bytesRemaining)
        assertEquals(77L, updated.expiryDate)
        assertEquals(42L, updated.lastAttemptAt)
    }

    @Test
    fun `unrecognized quota header keeps cached metadata while refresh still succeeds`() {
        val client = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(
                    request,
                    body = validBundle().toResponseBody(),
                    headers = mapOf("Subscription-Userinfo" to "server=opaque; quota=unknown"),
                )
            },
        )

        val updated = client.refresh(
            group().copy(bytesUsed = 123, bytesRemaining = 456, expiryDate = 789),
            now = 99,
        )

        assertEquals(123L, updated.bytesUsed)
        assertEquals(456L, updated.bytesRemaining)
        assertEquals(789L, updated.expiryDate)
        assertEquals(1, updated.serverCount)
        assertEquals(null, updated.lastRefreshErrorCode)
    }

    @Test
    fun `cyclic download failures terminate and retain the most specific safe category`() {
        val outer = java.io.IOException("private url")
        val nested = java.net.SocketTimeoutException("private endpoint")
        outer.initCause(nested)
        nested.initCause(outer)
        val client = DesktopSubscriptionClient(secureClient = fakeClient { throw outer })
        val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) { client.refresh(group()) }
        assertEquals("timeout", failure.errorCode)
        assertEquals("Subscription refresh timed out.", failure.message)
    }

    @Test
    fun `profile names remove embedded control characters and use the endpoint for empty labels`() {
        val prefix = "vless://00000000-0000-4000-8000-000000000000@node.example:443?encryption=none&security=tls#"
        for ((fragment, expected) in listOf("Node%01%7FA" to "NodeA", "%7F" to "node.example:443")) {
            val client = DesktopSubscriptionClient(
                secureClient = fakeClient { request ->
                    response(request, (prefix + fragment).toResponseBody())
                },
            )
            assertEquals(expected, client.refresh(group()).profiles.single().name)
        }
    }

    private fun fakeClient(block: (Request) -> Response): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> block(chain.request()) })
        .build()

    private fun response(
        request: Request,
        body: ResponseBody,
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("fake response")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .body(body)
        .build()

    private fun group() = DesktopSubscriptionGroup(
        id = "subscription-a",
        name = "Primary",
        url = "https://subscription.example/list",
    )

    private fun validBundle(): String {
        val link = "vless://00000000-0000-4000-8000-000000000000@node.example:443?" +
            "encryption=none&security=tls&sni=node.example#Primary"
        return java.util.Base64.getEncoder().encodeToString(link.toByteArray())
    }

    private class FailingReadBody : ResponseBody() {
        override fun contentType() = null

        override fun contentLength(): Long = -1

        override fun source() = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                throw IllegalStateException("private detail")
            }
        }.buffer()
    }
}
