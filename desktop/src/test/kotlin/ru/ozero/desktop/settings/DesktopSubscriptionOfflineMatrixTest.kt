package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult

class DesktopSubscriptionOfflineMatrixTest {
    @Test
    @OptIn(ExperimentalTestApi::class)
    fun `subscription candidates remain untested until a probe result exists`() = runComposeUiTest {
        val body = listOf("First", "Available").mapIndexed { index, name ->
            "vless://00000000-0000-4000-8000-00000000000$index@node$index.example:443" +
                "?type=tcp&security=none#$name"
        }.joinToString("\n")
        val client = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(request, body = body.toResponseBody())
            },
        )
        val profiles = client.refresh(group()).profiles

        assertEquals(listOf("First", "Available"), profiles.map { it.name })
        val untested = SingboxProbePresentation()
        val tested = SingboxProbePresentation(
            results = mapOf(profiles[1].id to DesktopServerProbeResult(latencyMs = 42)),
        )
        var untestedLabels = emptyList<String>()
        var testedLabels = emptyList<String>()
        setContent {
            untestedLabels = profiles.map { singboxProbeLabel(it.id, untested) }
            testedLabels = profiles.map { singboxProbeLabel(it.id, tested) }
        }
        runOnIdle {
            assertEquals(listOf("Не проверен", "Не проверен"), untestedLabels)
            assertEquals(listOf("Не проверен", "42 ms"), testedLabels)
        }
    }

    @Test
    fun `secure and insecure TLS settings select only their injected fake HTTP client`() {
        val selected = mutableListOf<String>()
        val secure = fakeClient { request ->
            selected += "secure"
            assertEquals("OzeroVPN Desktop", request.header("User-Agent"))
            assertTrue(request.header("Accept").orEmpty().contains("application/json"))
            response(request, body = validBundle().toResponseBody())
        }
        val insecure = fakeClient { request ->
            selected += "insecure"
            response(request, body = validBundle().toResponseBody())
        }
        val client = DesktopSubscriptionClient(secureClient = secure, insecureClient = insecure)

        assertEquals(1, client.refresh(group(allowInsecureTls = false), now = 11L).serverCount)
        assertEquals(1, client.refresh(group(allowInsecureTls = true), now = 12L).serverCount)
        assertEquals(listOf("secure", "insecure"), selected)
    }

    @Test
    fun `HTTP authorization response empty body and malformed content map to safe error codes`() {
        val cases = listOf(
            401 to "private bearer secret", // The response body must never become the displayed diagnostic.
            200 to null,
            200 to "",
            200 to "not a subscription",
        )
        cases.forEachIndexed { index, (code, bodyText) ->
            val client = DesktopSubscriptionClient(
                secureClient = fakeClient { request ->
                    response(request, code = code, body = bodyText?.toResponseBody())
                }
            )

            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                client.refresh(group(), now = 1L)
            }

            assertEquals(
                if (code == 401) "http" else "no_profiles",
                failure.errorCode,
                "response case ${index + 1} (HTTP $code, bodyPresent=${bodyText != null})",
            )
            assertFalse(failure.message.orEmpty().contains("bearer"))
        }
    }

    @Test
    fun `invalid and unsupported URLs fail before making any fake request`() {
        var requests = 0
        val client = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                requests++
                response(request, body = validBundle().toResponseBody())
            }
        )

        listOf("file:///etc/passwd", "ftp://example.com/sub", "https://", "not a URL").forEach { url ->
            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                client.refresh(group().copy(url = url))
            }
            assertEquals("invalid_url", failure.errorCode)
        }
        assertEquals(0, requests)
    }

    @Test
    fun `network cause classification distinguishes TLS timeout DNS IO and unknown`() {
        val failures = listOf(
            SSLHandshakeException("certificate error")
                .apply { initCause(CertificateException("issuer")) } to "tls_certificate",
            SSLPeerUnverifiedException("hostname mismatch") to "tls_certificate",
            SSLHandshakeException("peer closed the connection") to "network",
            SSLException("TLS record read failed", SocketTimeoutException("private.example")) to "timeout",
            IOException("wrapper", SocketTimeoutException("timed out")) to "timeout",
            IOException("wrapper", UnknownHostException("private.example")) to "dns",
            IOException("offline") to "network",
            IllegalStateException("unexpected") to "unknown",
        )

        failures.forEach { (cause, expected) ->
            val client = DesktopSubscriptionClient(secureClient = fakeClient { throw cause })
            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                client.refresh(group())
            }
            assertEquals(expected, failure.errorCode)
            assertFalse(failure.message.orEmpty().contains("private.example"))
        }
    }

    @Test
    fun `declared and streamed body size limits reject oversized responses`() {
        val declared = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(request, body = SizedBody(contentLength = MAX_BODY_BYTES + 1, bytes = byteArrayOf(1)))
            }
        )
        val declaredFailure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
            declared.refresh(group())
        }
        assertEquals("body_too_large", declaredFailure.errorCode)

        val streamed = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(
                    request,
                    body = SizedBody(
                        contentLength = -1,
                        bytes = ByteArray((MAX_BODY_BYTES + 1).toInt()) { 'x'.code.toByte() },
                    ),
                )
            }
        )
        val streamedFailure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
            streamed.refresh(group())
        }
        assertEquals("body_too_large", streamedFailure.errorCode)
        assertFalse(streamedFailure.message.orEmpty().contains("x".repeat(32)))
    }

    @Test
    fun `failed batch refresh retains cached profiles and the next success clears retry metadata`() = runBlocking {
        val cached = profile("cached")
        val old = group().copy(
            lastUpdated = 100L,
            lastAttemptAt = 100L,
            lastRefreshErrorCode = "timeout",
            profiles = listOf(cached),
            serverCount = 1,
        )
        val unavailable = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(request, code = 503, body = "temporarily unavailable".toResponseBody())
            }
        )
        val failed = refreshDesktopSubscriptionBatch(listOf(old), attemptedAt = 200L) { group, now ->
            unavailable.refresh(group, now)
        }.single()
        assertEquals(100L, failed.lastUpdated)
        assertEquals(200L, failed.lastAttemptAt)
        assertEquals("http", failed.lastRefreshErrorCode)
        assertEquals(listOf(cached), failed.profiles)

        val recovered = DesktopSubscriptionClient(
            secureClient = fakeClient { request ->
                response(request, body = validBundle().toResponseBody())
            }
        )
        val refreshed = refreshDesktopSubscriptionBatch(listOf(failed), attemptedAt = 300L) { group, now ->
            recovered.refresh(group, now)
        }.single()
        assertEquals(300L, refreshed.lastUpdated)
        assertEquals(300L, refreshed.lastAttemptAt)
        assertEquals(null, refreshed.lastRefreshErrorCode)
        assertEquals(1, refreshed.serverCount)
        assertFalse(refreshed.profiles.single().id == cached.id)
    }

    private fun fakeClient(block: (Request) -> Response): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> block(chain.request()) })
        .build()

    private fun response(
        request: Request,
        code: Int = 200,
        body: ResponseBody? = "".toResponseBody(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("fake response")
        .body(body ?: ByteArray(0).toResponseBody())
        .build()

    private fun group(allowInsecureTls: Boolean = false) = DesktopSubscriptionGroup(
        id = "subscription-a",
        name = "Primary",
        url = "https://subscription.example/list",
        allowInsecureTls = allowInsecureTls,
    )

    private fun profile(id: String) = DesktopSubscriptionProfile(id, id, "{}")

    private fun validBundle(): String {
        val link = "vless://00000000-0000-4000-8000-000000000000@node.example:443?" +
            "encryption=none&security=tls&sni=node.example#Primary"
        return java.util.Base64.getEncoder().encodeToString(link.toByteArray())
    }

    private class SizedBody(
        private val contentLength: Long,
        private val bytes: ByteArray,
    ) : ResponseBody() {
        override fun contentType() = "text/plain".toMediaType()
        override fun contentLength(): Long = contentLength
        override fun source(): BufferedSource = Buffer().write(bytes)
    }

    private companion object {
        const val MAX_BODY_BYTES = 8L * 1024 * 1024
    }
}
