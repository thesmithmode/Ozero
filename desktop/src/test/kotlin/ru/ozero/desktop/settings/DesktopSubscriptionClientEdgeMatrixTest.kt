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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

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

    @ParameterizedTest
    @ValueSource(strings = ["server=opaque; quota=unknown", "plan=2; version=3", "expire=9223372036854775808"])
    fun `unrecognized quota header keeps cached metadata while refresh still succeeds`(header: String) {
        val client = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(
                    request,
                    body = validBundle().toResponseBody(),
                    headers = mapOf("Subscription-Userinfo" to header),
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
    fun `explicit zero quota replaces cached metadata while valid mixed fields survive overflow`() {
        for ((header, expectedUsed, expectedRemaining) in listOf(
            Triple("plan=2; total=0", 0L, 0L),
            Triple("plan=2; upload=9223372036854775808; download=7; total=20", 7L, 13L),
        )) {
            val client = DesktopSubscriptionClient(
                secureClient = fakeClient { request ->
                    response(request, validBundle().toResponseBody(), mapOf("Subscription-Userinfo" to header))
                },
            )
            val updated = client.refresh(group().copy(bytesUsed = 123, bytesRemaining = 456, expiryDate = 789))
            assertEquals(expectedUsed, updated.bytesUsed)
            assertEquals(expectedRemaining, updated.bytesRemaining)
            assertEquals(0L, updated.expiryDate)
        }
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

    @Test
    fun `one invalid desktop address does not discard independently valid subscription servers`() {
        val tooLongLabel = "a".repeat(64)
        fun entry(tag: String, host: String): String = """
            {"type":"vless","tag":"$tag","server":"$host","server_port":443,
            "uuid":"00000000-0000-4000-8000-000000000000","tls":{"enabled":true}}
        """.trimIndent()
        val bad = entry("Invalid", "$tooLongLabel.example")
        val good = entry("Valid", "node.example")
        fun refresh(vararg entries: String): DesktopSubscriptionGroup {
            val body = """{"outbounds":[${entries.joinToString(",")}]}"""
            return DesktopSubscriptionClient(
                secureClient = fakeClient { request -> response(request, body.toResponseBody()) },
            ).refresh(group())
        }

        for (entries in listOf(arrayOf(bad, good), arrayOf(good, bad))) {
            val result = refresh(*entries)
            assertEquals(listOf("Valid"), result.profiles.map(DesktopSubscriptionProfile::name))
            assertEquals(1, result.serverCount)
        }
        val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) { refresh(bad) }
        assertEquals("no_profiles", failure.errorCode)
        assertFalse(failure.message.orEmpty().contains(tooLongLabel))
    }

    @Test
    fun `insecure TLS applies only to the initial request and redirects use secure transport`() {
        val calls = mutableListOf<String>()
        val redirectBody = TrackingBody()
        val client = DesktopSubscriptionClient(
            insecureClient = fakeClient { request ->
                calls += "insecure:" + request.url.host
                response(request, redirectBody, mapOf("Location" to "https://other.example/next"))
                    .newBuilder().code(302).build()
            },
            secureClient = fakeClient { request ->
                calls += "secure:" + request.url.host
                if (request.url.host == "other.example") {
                    response(request, "".toResponseBody(), mapOf("Location" to "https://subscription.example/final"))
                        .newBuilder().code(307).build()
                } else {
                    response(request, validBundle().toResponseBody())
                }
            },
        )

        val updated = client.refresh(group().copy(allowInsecureTls = true))
        assertEquals(1, updated.serverCount)
        assertEquals(
            listOf("insecure:subscription.example", "secure:other.example", "secure:subscription.example"),
            calls,
        )
        assertTrue(redirectBody.closed)
    }

    @Test
    fun `https downgrade is rejected before sending a request and closes the response`() {
        for (allowInsecure in listOf(false, true)) {
            val calls = mutableListOf<String>()
            val redirectBody = TrackingBody()
            val redirect = fakeClient { request ->
                calls += request.url.scheme
                response(request, redirectBody, mapOf("Location" to "http://private.example/secret"))
                    .newBuilder().code(301).build()
            }
            val client = DesktopSubscriptionClient(secureClient = redirect, insecureClient = redirect)
            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                client.refresh(group().copy(allowInsecureTls = allowInsecure))
            }
            assertEquals("http", failure.errorCode)
            assertFalse(failure.message.orEmpty().contains("private.example"))
            assertEquals(listOf("https"), calls)
            assertTrue(redirectBody.closed)
        }
    }

    @Test
    fun `http subscriptions can redirect to https and subsequent downgrade is rejected`() {
        val calls = mutableListOf<String>()
        val secure = fakeClient { request ->
            calls += request.url.scheme
            if (request.url.isHttps) {
                response(request, "".toResponseBody(), mapOf("Location" to "http://subscription.example/end"))
                    .newBuilder().code(308).build()
            } else {
                response(request, "".toResponseBody(), mapOf("Location" to "https://subscription.example/next"))
                    .newBuilder().code(303).build()
            }
        }
        val insecure = fakeClient { error("unexpected") }
        val client = DesktopSubscriptionClient(secureClient = secure, insecureClient = insecure)
        val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
            client.refresh(group().copy(url = "http://subscription.example/list", allowInsecureTls = true))
        }
        assertEquals("http", failure.errorCode)
        assertEquals(listOf("http", "https"), calls)
    }

    @Test
    fun `http subscriptions retain ordinary redirects without insecure TLS`() {
        val calls = mutableListOf<String>()
        val secure = fakeClient { request ->
            calls += request.url.toString()
            when (request.url.encodedPath) {
                "/list" -> response(request, "".toResponseBody(), mapOf("Location" to "/next"))
                    .newBuilder().code(302).build()
                "/next" -> response(request, "".toResponseBody(), mapOf("Location" to "https://other.example/end"))
                    .newBuilder().code(301).build()
                else -> response(request, validBundle().toResponseBody())
            }
        }
        val insecure = fakeClient { error("unexpected") }
        val client = DesktopSubscriptionClient(secureClient = secure, insecureClient = insecure)
        val result = client.refresh(group().copy(url = "http://subscription.example/list", allowInsecureTls = true))
        assertEquals(1, result.serverCount)
        assertEquals(
            listOf("http://subscription.example/list", "http://subscription.example/next", "https://other.example/end"),
            calls,
        )
    }

    @Test
    fun `redirects resolve relative locations and stop after the follow up limit`() {
        for (code in listOf(300, 301, 302, 303, 307, 308)) {
            val calls = mutableListOf<String>()
            val secure = fakeClient { request ->
                calls += request.url.encodedPath
                if (calls.size == 1) {
                    response(request, "".toResponseBody(), mapOf("Location" to "/next"))
                        .newBuilder().code(code).build()
                } else {
                    response(request, validBundle().toResponseBody())
                }
            }
            DesktopSubscriptionClient(secureClient = secure).refresh(group())
            assertEquals(listOf("/list", "/next"), calls)
        }
        var calls = 0
        val looping = fakeClient { request ->
            calls++
            response(request, "".toResponseBody(), mapOf("Location" to "/list")).newBuilder().code(302).build()
        }
        val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
            DesktopSubscriptionClient(secureClient = looping).refresh(group())
        }
        assertEquals("http", failure.errorCode)
        assertEquals(21, calls)
    }

    @Test
    fun `missing or invalid redirect locations fail without another request`() {
        for (location in listOf(null, "ftp://private.example/secret", "https://[invalid/secret")) {
            var calls = 0
            val body = TrackingBody()
            val secure = fakeClient { request ->
                calls++
                val headers = location?.let { mapOf("Location" to it) } ?: emptyMap()
                response(request, body, headers).newBuilder().code(302).build()
            }
            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                DesktopSubscriptionClient(secureClient = secure).refresh(group())
            }
            assertEquals("http", failure.errorCode)
            assertEquals(1, calls)
            assertTrue(body.closed)
            assertFalse(failure.message.orEmpty().contains("private.example"))
            assertFalse(failure.message.orEmpty().contains("secret"))
        }
    }

    @Test
    fun `certificate failure after an insecure initial request remains a TLS error`() {
        val calls = mutableListOf<String>()
        val body = TrackingBody()
        val insecure = fakeClient { request ->
            calls += "insecure"
            response(request, body, mapOf("Location" to "https://private.example/secret"))
                .newBuilder().code(302).build()
        }
        val secure = fakeClient {
            calls += "secure"
            throw javax.net.ssl.SSLPeerUnverifiedException("Certificate rejected")
        }
        val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
            DesktopSubscriptionClient(secureClient = secure, insecureClient = insecure)
                .refresh(group().copy(allowInsecureTls = true))
        }
        assertEquals("tls_certificate", failure.errorCode)
        assertEquals(listOf("insecure", "secure"), calls)
        assertTrue(body.closed)
        assertFalse(failure.message.orEmpty().contains("private.example"))
    }

    private class TrackingBody : ResponseBody() {
        var closed = false
        private val tracked = object : ForwardingSource(Buffer()) {
            override fun close() {
                closed = true
                super.close()
            }
        }.buffer()

        override fun contentType() = null
        override fun contentLength(): Long = 0
        override fun source() = tracked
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
