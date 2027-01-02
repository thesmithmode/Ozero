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
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import org.junit.jupiter.api.Test

class SubscriptionDownloadRouteTest {
    private val direct = Any()
    private val proxy = Any()
    private var allowed = SubscriptionRoutePolicy.DIRECT_THEN_PROXY
    private var lookups = 0

    private fun route(
        verifiedTls: Boolean = true,
        session: Any? = proxy,
        responseFailure: (Throwable) -> Boolean = { false },
    ) = SubscriptionDownloadRoute(
        direct = direct,
        policy = { allowed },
        verifiedTls = verifiedTls,
        activeProxy = { client ->
            assertSame(direct, client)
            lookups++
            session
        },
        responseFailure = responseFailure,
    )

    @Test
    fun `proxy route reuses one binding for confirmation and respects route revocation`() {
        allowed = SubscriptionRoutePolicy.PROXY_ONLY
        val route = route()

        assertSame(proxy, route.initial())
        allowed = SubscriptionRoutePolicy.DIRECT_THEN_PROXY
        assertSame(proxy, route.initial())
        val failure = UnknownHostException()
        assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
        allowed = SubscriptionRoutePolicy.DIRECT_ONLY
        assertFailsWith<IOException> { route.initial() }
        assertEquals(1, lookups)
    }

    @Test
    fun `only explicitly permitted routes can acquire a verified proxy session`() {
        val failure = SocketTimeoutException()
        allowed = SubscriptionRoutePolicy.DIRECT_ONLY
        val directOnly = route()
        assertSame(direct, directOnly.initial())
        assertSame(failure, assertFailsWith<IOException> { directOnly.retry(failure) })

        allowed = SubscriptionRoutePolicy.PROXY_ONLY
        val unverified = route(verifiedTls = false)
        assertFailsWith<IOException> { unverified.initial() }
        assertSame(failure, assertFailsWith<IOException> { route().retry(failure) })
        assertEquals(0, lookups)

        val unavailable = route(session = null)
        assertFailsWith<IOException> { unavailable.initial() }
        allowed = SubscriptionRoutePolicy.DIRECT_THEN_PROXY
        assertSame(failure, assertFailsWith<IOException> { unavailable.retry(failure) })
        assertEquals(2, lookups)
    }

    @Test
    fun `verified transport failures bind a session from a direct route`() {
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
            assertSame(proxy, route.retry(IOException("transport wrapper", failure)), failure.javaClass.simpleName)
            assertSame(proxy, route.initial())
        }
        assertEquals(failures.size, lookups)
    }

    @Test
    fun `response failures and nontransport causes never trigger proxy retry`() {
        val response = IOException("response failure", EOFException())
        val cyclic = IOException("one")
        val other = IOException("two", cyclic)
        cyclic.initCause(other)
        val failures = listOf(
            response,
            cyclic,
            IOException("plain"),
            ProtocolException("invalid framing"),
            SSLException("not eligible"),
            CertificateException(),
            CertPathValidatorException(),
            CancellationException(),
        )
        val route = route(responseFailure = { it === response })

        for (failure in failures) {
            val outer = IOException("transport wrapper", failure)
            assertSame(outer, assertFailsWith<IOException> { route.retry(outer) }, failure.javaClass.simpleName)
        }
        assertEquals(0, lookups)
    }

    @Test
    fun `response trust and cancellation errors override an outer transport failure`() {
        val response = IOException("HTTP 503")
        val route = route(responseFailure = { it === response })
        val causes = listOf(
            response,
            SSLHandshakeException("TLS"),
            CertificateException(),
            CertPathValidatorException(),
            CancellationException(),
        )
        for (cause in causes) {
            val failure = SocketException().apply { initCause(cause) }
            assertSame(failure, assertFailsWith<IOException> { route.retry(failure) })
        }
        assertEquals(0, lookups)
    }

}
