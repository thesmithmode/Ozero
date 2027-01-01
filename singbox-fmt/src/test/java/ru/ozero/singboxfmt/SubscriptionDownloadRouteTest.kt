package ru.ozero.singboxfmt

import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import org.junit.jupiter.api.Test

class SubscriptionDownloadRouteTest {
    private val direct = Any()
    private val proxy = Any()
    private val responseFailure = IOException("HTTP 503")
    private var policy = SubscriptionRoutePolicy.DIRECT_THEN_PROXY

    private fun route(verifiedTls: Boolean = true, activeProxy: (Any) -> Any? = { proxy }) =
        SubscriptionDownloadRoute(direct, { policy }, verifiedTls, activeProxy, { it === responseFailure })

    @Test
    fun `transport failures can switch to proxy even when wrapped`() {
        val failures = listOf(
            UnknownHostException(),
            SocketTimeoutException(),
            SocketException(),
            EOFException(),
            ProtocolException("unexpected end of stream"),
        )
        for (failure in failures) {
            val route = route()
            assertSame(direct, route.initial())
            assertSame(proxy, route.retry(IOException(failure)), failure.toString())
        }
    }

    @Test
    fun `response trust and cancellation errors override an outer transport failure`() {
        val route = route { error("Proxy must not be consulted") }
        val causes = listOf(
            responseFailure,
            SSLHandshakeException("TLS"),
            CertificateException(),
            CertPathValidatorException(),
            CancellationException(),
        )
        for (cause in causes) {
            val failure = SocketException().apply { initCause(cause) }
            assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
        }
    }

    @Test
    fun `unknown IO and protocol errors do not trigger a retry`() {
        val route = route { error("Proxy must not be consulted") }
        for (failure in listOf(IOException(), ProtocolException("bad status line"))) {
            assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
        }
    }

    @Test
    fun `a cycle in the cause chain stops the retry decision`() {
        var inspected = 0
        val route = SubscriptionDownloadRoute(direct, { policy }, true, { proxy }) {
            check(++inspected <= 2) { "Cause chain traversed repeatedly" }
            false
        }
        val cycle = SocketException()
        cycle.initCause(IOException(cycle))
        assertSame(cycle, assertFailsWith<IOException> { route.retry(cycle) })
    }

    @Test
    fun `confirmation reuses the bound client until proxy permission is revoked`() {
        var bindings = 0
        val route = route { client ->
            assertSame(direct, client)
            bindings++
            proxy
        }
        assertSame(direct, route.initial())
        assertEquals(0, bindings)
        assertSame(proxy, route.retry(UnknownHostException()))
        assertSame(proxy, route.initial())
        val failure = SocketTimeoutException()
        assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
        policy = SubscriptionRoutePolicy.DIRECT_ONLY
        assertFailsWith<IOException> { route.initial() }
        assertEquals(1, bindings)
    }

    @Test
    fun `proxy only never falls back to direct when the session is absent`() {
        policy = SubscriptionRoutePolicy.PROXY_ONLY
        assertSame(proxy, route().initial())
        assertFailsWith<IOException> { route { null }.initial() }
    }

    @Test
    fun `direct only policy is rechecked after the initial request`() {
        val route = route { error("Proxy permission revoked") }
        assertSame(direct, route.initial())
        policy = SubscriptionRoutePolicy.DIRECT_ONLY
        val failure = UnknownHostException()
        assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
    }

    @Test
    fun `unverified TLS or an absent session preserves the direct error`() {
        val insecure = route(verifiedTls = false) { error("Insecure client must not bind") }
        for (route in listOf(insecure, route { null })) {
            val failure = SocketTimeoutException()
            assertSame(direct, route.initial())
            assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
        }
    }
}
