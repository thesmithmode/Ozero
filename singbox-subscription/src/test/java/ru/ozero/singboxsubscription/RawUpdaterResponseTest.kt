package ru.ozero.singboxsubscription

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.security.cert.CertPathValidatorException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawUpdaterResponseTest : RawUpdaterTestFixture() {
    @Test
    fun `should return failure on network error`() = runBlocking {
        server.shutdown()

        val g = SubscriptionGroup(id = 1L, name = "Test", subscriptionUrl = "http://127.0.0.1:1/sub")
        groupDao.groups.add(g)

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        val updated = groupDao.groups.first { it.id == g.id }
        assertTrue(updated.lastAttemptAt > 0L)
        assertEquals(SubscriptionRefreshErrorCode.NETWORK, updated.lastRefreshErrorCode)
    }

    @Test
    fun `should keep builtin subscriptions on system trust client`() = runBlocking {
        val systemCalls = AtomicInteger(0)
        val userCaCalls = AtomicInteger(0)
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    systemCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
            groupDao = groupDao,
            profileDao = profileDao,
            systemCaOkHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    userCaCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
        )
        server.enqueue(MockResponse().setBody(vless1))
        val g = group().copy(isBuiltin = true)
        groupDao.update(g)

        val result = rawUpdater.refresh(g)

        assertTrue(result.isSuccess, "Expected success but got ${result.exceptionOrNull()}")
        assertEquals(1, systemCalls.get())
        assertEquals(0, userCaCalls.get())
    }

    @Test
    fun `should use system trust client for custom subscriptions`() = runBlocking {
        val systemCalls = AtomicInteger(0)
        val userCaCalls = AtomicInteger(0)
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    systemCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
            groupDao = groupDao,
            profileDao = profileDao,
            systemCaOkHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    userCaCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
        )
        server.enqueue(MockResponse().setBody(vless1))
        val g = group().copy(isBuiltin = false)

        val result = rawUpdater.refresh(g)

        assertTrue(result.isSuccess, "Expected success but got ${result.exceptionOrNull()}")
        assertEquals(0, systemCalls.get())
        assertEquals(1, userCaCalls.get())
    }

    @Test
    fun `should keep custom subscription strict after certificate failure`() = runBlocking {
        val systemCalls = AtomicInteger(0)
        val userCaCalls = AtomicInteger(0)
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    systemCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
            groupDao = groupDao,
            profileDao = profileDao,
            systemCaOkHttpClient = OkHttpClient.Builder()
                .addInterceptor {
                    userCaCalls.incrementAndGet()
                    throw SSLHandshakeException("Trust anchor for certification path not found")
                }
                .build(),
        )
        val g = group().copy(isBuiltin = false)

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(1, userCaCalls.get())
        assertEquals(0, systemCalls.get())
    }

    @Test
    fun `should use isolated insecure client only when user enables it`() = runBlocking {
        val insecureCalls = AtomicInteger(0)
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient(),
            groupDao = groupDao,
            profileDao = profileDao,
            systemCaOkHttpClient = OkHttpClient.Builder()
                .addInterceptor { throw SSLHandshakeException("certificate path") }
                .build(),
            insecureOkHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    insecureCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
        )
        server.enqueue(MockResponse().setBody(vless1))

        val group = group().copy(allowInsecureTls = true)
        groupDao.update(group)
        val result = rawUpdater.refresh(group, allowInsecureRetry = true)

        assertTrue(result.isSuccess)
        assertEquals(1, insecureCalls.get())
    }

    @Test
    fun `builtin subscription never uses insecure retry client`() = runBlocking {
        val systemCalls = AtomicInteger(0)
        val insecureCalls = AtomicInteger(0)
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    systemCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
            groupDao = groupDao,
            profileDao = profileDao,
            systemCaOkHttpClient = OkHttpClient.Builder()
                .addInterceptor { throw SSLHandshakeException("certificate path") }
                .build(),
            insecureOkHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    insecureCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
                .build(),
        )
        server.enqueue(MockResponse().setBody(vless1))

        val group = group().copy(isBuiltin = true)
        groupDao.update(group)
        val result = rawUpdater.refresh(group, allowInsecureRetry = true)

        assertTrue(result.isSuccess)
        assertEquals(1, systemCalls.get())
        assertEquals(0, insecureCalls.get())
    }

    @Test
    fun `should return failure on unsuccessful http response`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("temporarily unavailable"))
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("Subscription HTTP 503"))
        assertEquals(0, profileDao.profiles.size)
        assertEquals(
            SubscriptionRefreshErrorCode.HTTP,
            groupDao.groups.first { it.id == g.id }.lastRefreshErrorCode,
        )
    }

    @Test
    fun `should normalize TLS certificate validation failures`() = runBlocking {
        listOf(
            SSLHandshakeException("Chain validation failed: bad cert"),
            SSLHandshakeException("Trust anchor for certification path not found"),
            SSLHandshakeException("handshake").apply {
                initCause(CertPathValidatorException("PKIX path building failed"))
            },
        ).forEachIndexed { index, failure ->
            rawUpdater = RawUpdater(
                okHttpClient = OkHttpClient.Builder()
                    .addInterceptor { throw failure }
                    .build(),
                groupDao = groupDao,
                profileDao = profileDao,
            )
            val g = group(index + 10L)

            val result = rawUpdater.refresh(g)

            assertTrue(result.isFailure)
            assertEquals(
                "Subscription TLS certificate validation failed",
                result.exceptionOrNull()?.message,
            )
            assertEquals(
                SubscriptionRefreshErrorCode.TLS_CERTIFICATE,
                groupDao.groups.first { it.id == g.id }.lastRefreshErrorCode,
            )
        }
    }

    @Test
    fun `should preserve non certificate TLS failures`() = runBlocking {
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { throw SSLHandshakeException("connection closed") }
                .build(),
            groupDao = groupDao,
            profileDao = profileDao,
        )
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals("connection closed", result.exceptionOrNull()?.message)
    }

    @Test
    fun `should reject empty body without replacing cached profiles`() = runBlocking {
        server.enqueue(MockResponse().setBody(""))
        val g = group()
        val existing = ru.ozero.singboxroom.entity.ProxyProfile(
            id = 8L,
            groupId = g.id,
            name = "Cached",
            beanBlob = byteArrayOf(1),
            protocolType = RawUpdater.PROTOCOL_VLESS,
        )
        profileDao.profiles.add(existing)

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(listOf(existing), profileDao.profiles)
        assertEquals(
            SubscriptionRefreshErrorCode.NO_PROFILES,
            groupDao.groups.first { it.id == g.id }.lastRefreshErrorCode,
        )
    }

    @Test
    fun `should reject bodyless successful response`() = runBlocking {
        rawUpdater = RawUpdater(
            okHttpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body("".toResponseBody())
                        .build()
                }
                .build(),
            groupDao = groupDao,
            profileDao = profileDao,
        )
        val g = group()

        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(0, profileDao.profiles.size)
    }

    @Test
    fun `should reject null body successful response`() = runBlocking {
        val mockedResponse = mockk<Response>(relaxed = true).apply {
            every { body } returns null
            every { isSuccessful } returns true
            every { header("Subscription-Userinfo") } returns null
            every { code } returns 200
        }
        val mockedCall = mockk<Call>(relaxed = true)
        every { mockedCall.enqueue(any()) } answers {
            (args.first() as Callback).onResponse(mockedCall, mockedResponse)
        }

        val mockedClient = mockk<OkHttpClient>()
        every { mockedClient.newCall(any()) } returns mockedCall
        rawUpdater = RawUpdater(
            okHttpClient = mockedClient,
            groupDao = groupDao,
            profileDao = profileDao,
        )

        val g = group()
        val result = rawUpdater.refresh(g)

        assertTrue(result.isFailure)
        assertEquals(0, profileDao.profiles.size)
    }

    @Test
    fun `should skip comment lines in raw body`() = runBlocking {
        server.enqueue(MockResponse().setBody("# header comment\n$vless1\n# another comment\n$vless2"))
        val g = group()

        rawUpdater.refresh(g)

        assertEquals(2, profileDao.profiles.size)
    }

    @Test
    fun `should set sequential userOrder on inserted profiles`() = runBlocking {
        server.enqueue(MockResponse().setBody("$vless1\n$vless2"))
        val g = group()

        rawUpdater.refresh(g)

        val orders = profileDao.profiles.sortedBy { it.userOrder }.map { it.userOrder }
        assertEquals(listOf(0, 1), orders)
    }
}
