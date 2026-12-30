package ru.ozero.singboxprocess

import android.content.Context
import android.net.ConnectivityManager
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxRuntimeDiagnosticsTest {
    private val runtimeSource by lazy {
        java.io.File("src/main/java/ru/ozero/singboxprocess/SingboxRuntime.kt").readText()
    }

    @Test
    fun `native messages distinguish a failed operation from an informational keyword`() {
        val expected = mapOf(
            "resolve failed" to NativeFailureCategory.DNS,
            "reality timed out" to NativeFailureCategory.TIMEOUT,
            "certificate rejected" to NativeFailureCategory.TLS,
            "tls dial error" to NativeFailureCategory.CONNECT,
            "socket reset" to NativeFailureCategory.REMOTE_CLOSED,
            "connection closed" to NativeFailureCategory.REMOTE_CLOSED,
            "broken pipe" to NativeFailureCategory.REMOTE_CLOSED,
            "refused" to NativeFailureCategory.CONNECT,
            "dial failed" to NativeFailureCategory.CONNECT,
            "no route" to NativeFailureCategory.CONNECT,
            "route unavailable" to NativeFailureCategory.CONNECT,
            "request failed" to null,
            "tls handshake complete" to null,
        )
        expected.forEach { (message, category) -> assertEquals(category, nativeFailureCategory(message), message) }
        for (keyword in listOf("ERROR", "TLS", "Reality", "certificate", "handshake", "DNS", "dial")) {
            assertTrue(keyword.shouldPromoteSingboxMessage(), keyword)
        }
        assertEquals("tls-certificate", nativeLogCategory("tls handshake"))
        assertEquals("remote-closed", nativeLogCategory("reality socket reset"))
        assertEquals("connect", nativeLogCategory("request refused"))
        assertEquals("route", nativeLogCategory("route unavailable"))
    }

    @Test
    fun `diagnostic collector ignores unclassified messages and deduplicates normalized tags`() {
        val emitted = mutableListOf<String>()
        val diagnostics = NativeFailureDiagnostics(emitted::add)
        diagnostics.recordNative("outbound=EDGE listener started")
        diagnostics.recordNative("outbound=EDGE operation failed")
        assertTrue(emitted.isEmpty())
        diagnostics.recordNative("outbound=EDGE route failed " + "x".repeat(500))
        diagnostics.recordNative("OUTBOUND edge dial refused")
        assertEquals(1, emitted.size)
        assertContains(emitted.single(), "outbound=edge category=CONNECT")
        assertEquals(320, emitted.single().substringAfter("message=").length)
        assertEquals("begin <redacted-json> end {partial", redactSingboxMessage("begin {} end {partial"))
    }

    @Test
    fun `missing ConnectivityManager fails with process specific error`() {
        val context = mockk<Context>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns null

        val error = assertFailsWith<IllegalStateException> { requireConnectivityManager(context) }

        assertContains(error.message.orEmpty(), "ConnectivityManager unavailable in :engine_singbox process")
    }

    @Test
    fun `redaction removes UUID password and key material`() {
        val message = "dial failed uuid=12345678-1234-1234-1234-123456789abc " +
            "password=password-value private_key=private-value public_key=public-value " +
            "serverAddress=server-address.example server=server.example " +
            "url=https://subscription.example/path?token=query-value {\"server\":\"json-server.example\"}"

        val redacted = redactSingboxMessage(message)

        assertFalse(redacted.contains("12345678-1234-1234-1234-123456789abc"))
        assertFalse(redacted.contains("password-value"))
        assertFalse(redacted.contains("private-value"))
        assertFalse(redacted.contains("public-value"))
        assertFalse(redacted.contains("query-value"))
        assertFalse(redacted.contains("server-address.example"))
        assertFalse(redacted.contains("server.example"))
        assertFalse(redacted.contains("json-server.example"))
        assertContains(redacted, "<redacted-json>")
    }

    @Test
    fun `redaction removes arbitrary custom headers inside native json diagnostics`() {
        val redacted = redactSingboxMessage(
            "config rejected: {\"headers\":{\"X-Private-Session\":\"secret-session-value\"}}",
        )

        assertFalse(redacted.contains("secret-session-value"))
        assertFalse(redacted.contains("X-Private-Session"))
        assertContains(redacted, "<redacted-json>")
    }

    @Test
    fun `redaction preserves context between separate balanced json fragments`() {
        val redacted = redactSingboxMessage(
            "request {\"headers\":{\"X-Secret\":\"first-secret\"}} failed before " +
                "retry {\"value\":\"second-secret with } and \\\"quoted\\\" text\"} completed",
        )

        assertEquals(
            "request <redacted-json> failed before retry <redacted-json> completed",
            redacted,
        )
        assertFalse(redacted.contains("first-secret"))
        assertFalse(redacted.contains("second-secret"))
    }

    @Test
    fun `redaction removes every supported secret shape`() {
        val secrets = listOf(
            "username=user-value",
            "token='token-value'",
            "authorization: bearer-value",
            "cookie=cookie-value",
            "short_id=short-value",
            "server_name=name-value",
            "host=host-value",
            "SNI=sni-value",
            "headers=header-value",
            "https://url-user:url-password@subscription.example/path?token=url-token#fragment",
        )

        val redacted = redactSingboxMessage(secrets.joinToString(" "))

        listOf(
            "user-value",
            "token-value",
            "bearer-value",
            "cookie-value",
            "short-value",
            "name-value",
            "host-value",
            "sni-value",
            "header-value",
            "url-user",
            "url-password",
            "url-token",
            "fragment",
        ).forEach { secret -> assertFalse(redacted.contains(secret)) }
    }

    @Test
    fun `libbox diagnostic keywords are promoted`() {
        assertTrue("connection closed".shouldPromoteSingboxMessage())
        assertTrue("TLS handshake failed".shouldPromoteSingboxMessage())
        assertFalse("started listener".shouldPromoteSingboxMessage())
    }

    @Test
    fun `native log categories discard raw endpoint and credentials`() {
        assertEquals(
            "reality-handshake",
            nativeLogCategory(
                "reality handshake failed server=private.example uuid=12345678-1234-1234-1234-123456789abc",
            ),
        )
        assertEquals("tls-certificate", nativeLogCategory("TLS certificate rejected for private.example"))
        assertEquals("remote-closed", nativeLogCategory("upstream EOF from private.example"))
        assertEquals(null, nativeLogCategory("listener started at private.example"))
    }

    @Test
    fun `native log classification prioritizes terminal transport state`() {
        assertEquals("remote-closed", nativeLogCategory("connection closed"))
        assertEquals("connect", nativeLogCategory("connect: connection refused"))
        assertEquals("dial", nativeLogCategory("dial tcp: timeout"))
        assertEquals("network-unavailable", nativeLogCategory("network unavailable"))
        assertEquals("remote-closed", nativeLogCategory("write: broken pipe"))
    }

    @Test
    fun `inactive command client state machine is absent`() {
        assertFalse(runtimeSource.contains("CommandClient"))
        assertFalse(runtimeSource.contains("NativeDiagnosticsSessionGuard"))
        assertFalse(runtimeSource.contains("launchNativeLogSubscription"))
    }

    @Test
    fun `native failure diagnostics preserve protect as the dominant failure`() {
        val emitted = mutableListOf<String>()
        val diagnostics = NativeFailureDiagnostics(emitted::add)

        diagnostics.recordNative("connect refused outbound primary server=private.example")
        diagnostics.recordNative("connect refused outbound primary server=private.example")
        diagnostics.recordNative("active VPN protect failed")
        diagnostics.recordNative("dns resolve failed outbound resolver")

        assertEquals(3, emitted.size)
        assertContains(emitted[0], "outbound=primary category=CONNECT dominant=CONNECT")
        assertContains(emitted[1], "outbound=unknown category=PROTECT_FAILED dominant=PROTECT_FAILED")
        assertContains(emitted[2], "outbound=resolver category=DNS dominant=PROTECT_FAILED")
        assertFalse(emitted[0].contains("private.example"))
    }

    @Test
    fun `native failure categories cover each actionable class`() {
        val cases = listOf(
            "protect failed" to NativeFailureCategory.PROTECT_FAILED,
            "default interface unavailable" to NativeFailureCategory.DEFAULT_INTERFACE,
            "dns resolve failed" to NativeFailureCategory.DNS,
            "reality handshake failed" to NativeFailureCategory.REALITY_HANDSHAKE,
            "tls handshake failed" to NativeFailureCategory.TLS,
            "connect refused" to NativeFailureCategory.CONNECT,
            "upstream EOF" to NativeFailureCategory.REMOTE_CLOSED,
            "request timeout" to NativeFailureCategory.TIMEOUT,
        )

        cases.forEach { (message, category) -> assertEquals(category, nativeFailureCategory(message)) }
        assertEquals(null, nativeFailureCategory("listener started"))
    }

    @Test
    fun `native failure categories preserve precedence for overlapping keywords`() {
        val cases = listOf(
            "protect dns timeout error" to NativeFailureCategory.PROTECT_FAILED,
            "default interface dns timeout error" to NativeFailureCategory.DEFAULT_INTERFACE,
            "dns reality handshake timeout error" to NativeFailureCategory.DNS,
            "reality tls handshake timeout error" to NativeFailureCategory.REALITY_HANDSHAKE,
            "tls handshake timeout reset error" to NativeFailureCategory.TLS,
            "timeout reset connect error" to NativeFailureCategory.TIMEOUT,
            "reset connect error" to NativeFailureCategory.REMOTE_CLOSED,
        )
        cases.forEach { (message, category) -> assertEquals(category, nativeFailureCategory(message), message) }
    }

    @Test
    fun `native failure diagnostics stay bounded per session`() {
        val emitted = mutableListOf<String>()
        val diagnostics = NativeFailureDiagnostics(emitted::add)

        repeat(17) { index ->
            diagnostics.record(NativeFailureCategory.CONNECT, "outbound-$index", "connect failed")
        }

        val atLimit = emitted.toList()
        diagnostics.record(NativeFailureCategory.CONNECT, "outbound-0", "duplicate at capacity")
        assertEquals(atLimit, emitted)
        assertEquals(16, emitted.size)
    }

    @Test
    fun `restart and stop close runtime resources`() {
        val restart = runtimeSource.substringAfter("if (oldServer != null)").substringBefore("val socketFile")
        val stop = runtimeSource
            .substringAfter("suspend fun stop(ownerId: Long? = null)")
            .substringBefore("fun isRunning()")
        val close = runtimeSource
            .substringAfter("private fun closeCommandServer")
            .substringBefore("private fun createCommandServer")

        assertContains(restart, "closeCommandServer(oldServer, closeService = true)")
        assertContains(stop, "closeCommandServer(it, closeService = true)")
        assertContains(close, "server.closeService()")
        assertContains(close, "server.close()")
    }
}
