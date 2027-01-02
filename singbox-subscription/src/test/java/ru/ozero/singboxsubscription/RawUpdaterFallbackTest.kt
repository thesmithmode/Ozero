package ru.ozero.singboxsubscription

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.ProxyProfile
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal fun fixedProxy(bind: SubscriptionProxySession): () -> SubscriptionProxySession = { bind }

class RawUpdaterFallbackTest : RawUpdaterTestFixture() {
    @Test
    fun `the session is captured before a direct failure and never replaced mid refresh`() = runBlocking {
        var current = 1
        val direct = OkHttpClient.Builder().addInterceptor {
            current = 2
            throw UnknownHostException()
        }.build()
        var captured = 0
        rawUpdater = RawUpdater(direct, groupDao, profileDao, proxySession = {
            val session = current
            { _: OkHttpClient ->
                captured = session
                null
            }
        })
        assertTrue(rawUpdater.refresh(group()).exceptionOrNull() is UnknownHostException)
        assertEquals(1, captured)
        assertTrue(profileDao.profiles.isEmpty())
    }

    @Test
    fun `connected only never attempts direct even after a proxy failure`() = runBlocking {
        val g = group()
        server.enqueue(MockResponse().setBody(vless1))
        assertEquals(1, rawUpdater.refresh(g).getOrThrow())
        val cached = profileDao.profiles.toList()
        val restricted = groupDao.groups.single().copy(updateWhenConnectedOnly = true)
        groupDao.groups[0] = restricted
        val direct = OkHttpClient.Builder().addInterceptor { error("direct access forbidden") }.build()
        val attempts = AtomicInteger()
        val proxy = OkHttpClient.Builder().addInterceptor {
            attempts.incrementAndGet()
            throw UnknownHostException()
        }.build()
        rawUpdater = RawUpdater(direct, groupDao, profileDao, proxySession = fixedProxy { proxy })
        assertTrue(rawUpdater.refresh(g).isFailure)
        assertEquals(1, attempts.get())
        assertEquals(cached, profileDao.profiles)
        assertEquals(restricted.lastUpdated, groupDao.groups.single().lastUpdated)
    }

    @Test
    fun `blocked direct without a session opens no connection`() = runBlocking {
        val direct = OkHttpClient.Builder().addInterceptor { error("direct access forbidden") }.build()
        rawUpdater = RawUpdater(direct, groupDao, profileDao, directAllowed = { false })
        assertTrue(rawUpdater.refresh(group()).exceptionOrNull() is IOException)
        assertEquals(0, server.requestCount)
        assertTrue(profileDao.profiles.isEmpty())
    }

    @Test
    fun `confirmation stays on the same proxy and cannot repeat fallback`() = runBlocking {
        val g = group()
        server.enqueue(MockResponse().setBody("$vless1\n$vless2"))
        assertEquals(2, rawUpdater.refresh(g).getOrThrow())
        server.takeRequest()
        val cached = profileDao.profiles.toList()
        val attempts = AtomicInteger()
        val direct = OkHttpClient.Builder().addInterceptor {
            attempts.incrementAndGet()
            throw UnknownHostException()
        }.build()
        var sessions = 0
        rawUpdater = RawUpdater(
            direct,
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                sessions++
                OkHttpClient()
            },
        )
        server.enqueue(MockResponse().setBody(vless1))
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue(rawUpdater.refresh(g).isFailure)
        assertEquals(1, attempts.get())
        assertEquals(1, sessions)
        assertEquals(3, server.requestCount)
        assertEquals(null, server.takeRequest().getHeader("Cache-Control"))
        assertEquals("no-cache", server.takeRequest().getHeader("Cache-Control"))
        assertEquals(cached, profileDao.profiles)
    }

    @Test
    fun `should retry network failure through available local proxy using selected trust client`() = runBlocking {
        val direct = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("unreachable") }.build()
        val retries = AtomicInteger()
        server.enqueue(MockResponse().setBody(vless1).addHeader("Subscription-Userinfo", "total=1000; upload=100"))
        rawUpdater = RawUpdater(
            okHttpClient = direct,
            groupDao = groupDao,
            profileDao = profileDao,
            proxySession = fixedProxy { selected ->
                assertTrue(selected === direct)
                retries.incrementAndGet()
                OkHttpClient()
            },
        )
        val g = group()

        assertEquals(1, rawUpdater.refresh(g).getOrThrow())
        assertEquals(1, retries.get())
        assertEquals(1, profileDao.profiles.size)
        assertEquals("mihomo/1.19.23", server.takeRequest().getHeader("User-Agent"))
    }

    @Test
    fun `should not consult fallback when first request succeeds`() = runBlocking {
        server.enqueue(MockResponse().setBody(vless1))
        rawUpdater = RawUpdater(
            OkHttpClient(),
            groupDao,
            profileDao,
            proxySession = fixedProxy { error("unexpected retry") },
        )

        assertEquals(1, rawUpdater.refresh(group()).getOrThrow())
    }

    @Test
    fun `should keep certificate failure on original trust route`() = runBlocking {
        val direct = OkHttpClient.Builder().addInterceptor { throw SSLHandshakeException("certificate") }.build()
        val retries = AtomicInteger()
        rawUpdater = RawUpdater(
            direct,
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                retries.incrementAndGet()
                OkHttpClient()
            },
        )

        assertTrue(rawUpdater.refresh(group()).isFailure)
        assertEquals(0, retries.get())
    }

    @Test
    fun `should not retry HTTP errors or invalid subscription content`() = runBlocking {
        val retries = AtomicInteger()
        rawUpdater = RawUpdater(
            OkHttpClient(),
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                retries.incrementAndGet()
                OkHttpClient()
            },
        )
        val g = group()
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setBody("not a subscription"))
        server.enqueue(MockResponse().setBody("x").setHeader("Content-Length", 16L * 1024 * 1024 + 1))

        repeat(3) { assertTrue(rawUpdater.refresh(g).isFailure) }
        assertEquals(0, retries.get())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `should preserve direct failure when no local proxy is available`() = runBlocking {
        val direct = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("unreachable") }.build()
        val retries = AtomicInteger()
        rawUpdater = RawUpdater(
            direct,
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                retries.incrementAndGet()
                null
            },
        )

        assertTrue(rawUpdater.refresh(group()).exceptionOrNull() is UnknownHostException)
        assertEquals(1, retries.get())
    }

    @Test
    fun `direct and nested socket timeouts retry once through fallback`() = runBlocking {
        val failures = listOf(
            SocketTimeoutException("timed out"),
            IOException("outer", SocketTimeoutException("timed out")),
        )
        for ((index, failure) in failures.withIndex()) {
            val directCalls = AtomicInteger()
            val proxyCalls = AtomicInteger()
            val retries = AtomicInteger()
            val direct = OkHttpClient.Builder().addInterceptor {
                directCalls.incrementAndGet()
                throw failure
            }.build()
            val proxy = OkHttpClient.Builder().addInterceptor { chain ->
                proxyCalls.incrementAndGet()
                chain.proceed(chain.request())
            }.build()
            rawUpdater = RawUpdater(
                direct,
                groupDao,
                profileDao,
                proxySession = fixedProxy {
                    retries.incrementAndGet()
                    proxy
                },
            )
            server.enqueue(MockResponse().setBody(vless1))

            assertEquals(1, rawUpdater.refresh(group(index.toLong() + 1)).getOrThrow())
            assertEquals(1, directCalls.get())
            assertEquals(1, retries.get())
            assertEquals(1, proxyCalls.get())
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `should stop after one failed fallback`() = runBlocking {
        val direct = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("unreachable") }.build()
        val retries = AtomicInteger()
        val fallbackCalls = AtomicInteger()
        rawUpdater = RawUpdater(
            direct,
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                retries.incrementAndGet()
                OkHttpClient.Builder().addInterceptor {
                    fallbackCalls.incrementAndGet()
                    throw IOException("proxy unavailable")
                }.build()
            },
        )

        assertTrue(rawUpdater.refresh(group()).isFailure)
        assertEquals(1, retries.get())
        assertEquals(1, fallbackCalls.get())
        assertEquals(0, profileDao.profiles.size)
    }

    @Test
    fun `should not send explicitly insecure retry through proxy`() = runBlocking {
        val insecure = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("unreachable") }.build()
        val retries = AtomicInteger()
        rawUpdater = RawUpdater(
            OkHttpClient(),
            groupDao,
            profileDao,
            insecureOkHttpClient = insecure,
            proxySession = fixedProxy {
                retries.incrementAndGet()
                OkHttpClient()
            },
        )

        assertTrue(rawUpdater.refresh(group().copy(isBuiltin = false), allowInsecureRetry = true).isFailure)
        assertEquals(0, retries.get())
    }

    @Test
    fun `should retry interrupted response body through fallback`() = runBlocking {
        val retries = AtomicInteger()
        val fallbackCalls = AtomicInteger()
        val direct = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        server.enqueue(
            MockResponse()
                .setBody("x".repeat(32_768))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        server.enqueue(MockResponse().setBody(vless1))
        rawUpdater = RawUpdater(
            direct,
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                retries.incrementAndGet()
                OkHttpClient.Builder().addInterceptor { chain ->
                    fallbackCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }.build()
            },
        )

        assertEquals(1, rawUpdater.refresh(group()).getOrThrow())
        assertEquals(1, retries.get())
        assertEquals(1, fallbackCalls.get())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `should cancel pending direct request without retry`() = runBlocking {
        val enqueued = CompletableDeferred<Unit>()
        val pendingCall = mockk<Call>(relaxed = true)
        every { pendingCall.enqueue(any()) } answers {
            enqueued.complete(Unit)
            Unit
        }
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns pendingCall
        rawUpdater = RawUpdater(
            client,
            groupDao,
            profileDao,
            proxySession = fixedProxy { error("cancel must not retry") },
        )
        val g = group()
        val job = launch { rawUpdater.refresh(g) }

        withTimeout(5_000) { enqueued.await() }
        job.cancelAndJoin()

        verify(exactly = 1) { pendingCall.cancel() }
        assertTrue(job.isCancelled)
        assertEquals(0, profileDao.profiles.size)
    }

    @Test
    fun `should cancel pending fallback request without saving profiles`() = runBlocking {
        val enqueued = CompletableDeferred<Unit>()
        val pendingCall = mockk<Call>(relaxed = true)
        every { pendingCall.enqueue(any()) } answers {
            enqueued.complete(Unit)
            Unit
        }
        val proxy = mockk<OkHttpClient>()
        every { proxy.newCall(any()) } returns pendingCall
        val direct = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("unreachable") }.build()
        rawUpdater = RawUpdater(direct, groupDao, profileDao, proxySession = fixedProxy { proxy })
        val g = group()
        val job = launch { rawUpdater.refresh(g) }

        withTimeout(5_000) { enqueued.await() }
        job.cancelAndJoin()

        verify(exactly = 1) { pendingCall.cancel() }
        assertTrue(job.isCancelled)
        assertEquals(0, profileDao.profiles.size)
    }

    @Test
    fun `nested TLS and cancellation failures do not retry`() = runBlocking {
        val g = group()
        val existing = ProxyProfile(
            id = 8L,
            groupId = g.id,
            name = "Cached",
            beanBlob = byteArrayOf(1),
            protocolType = RawUpdater.PROTOCOL_VLESS,
        )
        profileDao.profiles.add(existing)
        val causes = listOf(SSLException("TLS"), CancellationException("cancelled"))
        for (cause in causes) {
            val inner = IOException("inner", cause)
            val error = IOException("outer", inner)
            val calls = AtomicInteger()
            val client = OkHttpClient.Builder().addInterceptor {
                calls.incrementAndGet()
                throw error
            }.build()
            var retries = 0
            rawUpdater = RawUpdater(
                client,
                groupDao,
                profileDao,
                proxySession = fixedProxy {
                    retries++
                    null
                },
            )

            val failure = assertNotNull(rawUpdater.refresh(g).exceptionOrNull())
            assertSame(error, if (failure === error) failure else failure.cause)
            assertSame(inner, error.cause)
            assertSame(cause, inner.cause)
            assertEquals(1, calls.get())
            assertEquals(0, retries)
            assertEquals(listOf(existing), profileDao.profiles)
        }
    }
}
