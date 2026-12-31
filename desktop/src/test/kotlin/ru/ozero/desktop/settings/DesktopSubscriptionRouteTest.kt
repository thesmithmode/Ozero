package ru.ozero.desktop.settings

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.SubscriptionRoutePolicy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DesktopSubscriptionRouteTest {
    private val group = DesktopSubscriptionGroup("sub", "Test", "https://subscription.example/sub")
    private val session = Session()
    private val links = listOf("a", "b").map { node ->
        "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@$node.example:443?encryption=none"
    }

    @Test
    fun `connected only uses the session on the first request without enabling other groups`() {
        val routes = mutableListOf<Boolean>()
        val client = DesktopSubscriptionClient(
            secureClient = OkHttpClient.Builder().addInterceptor {
                routes += session.pending != null
                it.reply(links.first())
            }.build(),
            proxySession = { session },
        )
        assertEquals(1, client.refresh(group.copy(updateWhenConnectedOnly = true)).profiles.size)
        assertEquals(1, client.refresh(group).profiles.size)
        assertEquals(listOf(true, false), routes)
    }

    @Test
    fun `a bound session preserves trust and cancels in flight requests on loss`() {
        val original = OkHttpClient()
        val proxy = assertNotNull(session.bind(original))
        assertSame(original.sslSocketFactory, proxy.sslSocketFactory)
        assertSame(original.hostnameVerifier, proxy.hostnameVerifier)
        assertFalse(proxy.retryOnConnectionFailure)
        assertEquals(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", session.port)), proxy.proxy)
        val call = proxy.newCall(Request.Builder().url(group.url).build())
        val listener = proxy.eventListenerFactory.create(call)
        listener.callStart(call)
        assertFalse(call.isCanceled())
        session.invalidate()
        assertTrue(call.isCanceled())
        listener.callFailed(call, IOException())
        val stale = proxy.newCall(call.request())
        proxy.eventListenerFactory.create(stale).callStart(stale)
        assertTrue(stale.isCanceled())
        assertNull(Session(0).bind(original))
    }

    @Test
    fun `only an authorized network failure changes route and confirmation keeps that session`() {
        val initial = OkHttpClient.Builder().addInterceptor { it.reply(links.joinToString("\n")) }.build()
        val cached = DesktopSubscriptionClient(initial).refresh(group, 100)
        val attempts = mutableListOf<String>()
        val direct = OkHttpClient.Builder().addInterceptor {
            if (session.pending == null) {
                attempts += "direct"
                throw IOException("network", SocketTimeoutException())
            }
            val confirm = it.request().header("Cache-Control") == "no-cache"
            attempts += if (confirm) "confirm" else "proxy"
            if (confirm) it.reply("", 403) else it.reply(links.first())
        }.build()
        var sessions = 0
        val client = DesktopSubscriptionClient(
            secureClient = direct,
            routePolicy = { SubscriptionRoutePolicy.DIRECT_THEN_PROXY },
            proxySession = {
                sessions++
                session
            },
        )
        assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(cached, 200) }
        assertEquals(listOf("direct", "proxy", "confirm"), attempts)
        assertEquals(1, sessions)
        assertNull(session.pending)
        assertEquals(2, cached.profiles.size)
        assertEquals(100L, cached.lastUpdated)
    }

    @Test
    fun `reenabled automatic refresh keeps the cache and cannot bypass a missing session`() = runBlocking {
        val seed = OkHttpClient.Builder().addInterceptor { it.reply(links.first()) }.build()
        val cached = DesktopSubscriptionClient(seed).refresh(group, 100)
            .copy(updateWhenConnectedOnly = true, autoUpdate = true)
        var requests = 0
        val client = DesktopSubscriptionClient(
            secureClient = OkHttpClient.Builder().addInterceptor {
                requests++
                it.reply(links.last())
            }.build(),
        )
        val now = 1_000_000_000L
        val due = dueDesktopSubscriptions(listOf(cached), now)
        val result = refreshDesktopSubscriptionBatch(due, now, refresh = client::refreshCandidatePool).single()
        assertEquals(0, requests)
        assertTrue(result.updateWhenConnectedOnly)
        assertNotNull(result.lastRefreshErrorCode)
        assertEquals(cached.profiles, result.profiles)
        assertEquals(cached.lastUpdated, result.lastUpdated)
    }

    @Test
    fun `proxy only has no direct route on missing session failure or insecure setting`() {
        var calls = 0
        val direct = OkHttpClient.Builder().addInterceptor {
            calls++
            assertNotNull(session.pending)
            throw UnknownHostException()
        }.build()
        var sessions = 0
        val client = DesktopSubscriptionClient(
            secureClient = direct,
            insecureClient = direct,
            routePolicy = { SubscriptionRoutePolicy.PROXY_ONLY },
            proxySession = {
                sessions++
                if (sessions == 1) null else session
            },
        )
        repeat(2) { assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group) } }
        assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group.copy(allowInsecureTls = true)) }
        assertEquals(2, sessions)
        assertEquals(1, calls)
    }

    @Test
    fun `default policy and nested trust or content failures never send another request`() {
        val causes = listOf(SSLException("tls"), CertificateException(), IOException("invalid content"))
        for (cause in causes + UnknownHostException()) {
            var attempts = 0
            val direct = OkHttpClient.Builder().addInterceptor {
                attempts++
                throw IOException("outer", cause)
            }.build()
            val client = if (cause is UnknownHostException) {
                DesktopSubscriptionClient(secureClient = direct, proxySession = { session })
            } else {
                DesktopSubscriptionClient(
                    secureClient = direct,
                    routePolicy = { SubscriptionRoutePolicy.DIRECT_THEN_PROXY },
                    proxySession = { session },
                )
            }
            assertFailsWith<DesktopSubscriptionRefreshException> { client.refresh(group) }
            assertEquals(1, attempts)
        }
    }

    private fun Interceptor.Chain.reply(body: String, status: Int = 200) = Response.Builder()
        .request(request()).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
        .body(body.toResponseBody()).build()

    private class Session(override val port: Int = 1080) : DesktopSubscriptionSession {
        var pending: (() -> Unit)? = null
        private var valid = true

        override fun register(cancel: () -> Unit): Boolean {
            if (!valid) return false
            pending = cancel
            return true
        }

        override fun unregister(cancel: () -> Unit) {
            if (pending === cancel) pending = null
        }

        fun invalidate() {
            valid = false
            pending?.invoke()
        }
    }
}
