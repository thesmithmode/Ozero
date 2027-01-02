package ru.ozero.singboxsubscription

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RawUpdaterErrorClassifierCoverageTest {
    private val server = MockWebServer()
    private lateinit var groupDao: FakeSubscriptionGroupDao
    private lateinit var profileDao: FakeProxyProfileDao

    @BeforeEach
    fun setUp() {
        server.start()
        groupDao = FakeSubscriptionGroupDao()
        profileDao = FakeProxyProfileDao()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `HTTP retry classification follows retryable status ranges`() = runBlocking {
        val updater = RawUpdater(OkHttpClient(), groupDao, profileDao)
        val cases = listOf(
            400 to false,
            408 to true,
            425 to true,
            429 to true,
            500 to true,
            599 to true,
            600 to false,
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val status = request.requestUrl?.pathSegments?.lastOrNull()?.toIntOrNull() ?: 404
                return MockResponse().setResponseCode(status)
            }
        }

        for ((status, transient) in cases) {
            val group = addGroup(path = "/sub/$status")
            val failure = updater.refresh(group).exceptionOrNull()

            assertNotNull(failure, "HTTP $status should fail refresh")
            assertEquals("Subscription HTTP $status", failure.message)
            assertEquals(SubscriptionRefreshErrorCode.HTTP, groupDao.getById(group.id)?.lastRefreshErrorCode)
            assertEquals(transient, isTransientSubscriptionRefreshFailure(failure), "HTTP $status")
        }
    }

    @Test
    fun `no profiles and oversized bodies are terminal refresh failures`() = runBlocking {
        val updater = RawUpdater(OkHttpClient(), groupDao, profileDao)
        server.enqueue(MockResponse().setBody("not a supported subscription"))
        server.enqueue(
            MockResponse()
                .setBody("x")
                .setHeader("Content-Length", 16L * 1024 * 1024 + 1),
        )

        for (index in 0..1) {
            val failure = updater.refresh(addGroup(index + 1L)).exceptionOrNull()

            assertNotNull(failure)
            assertFalse(isTransientSubscriptionRefreshFailure(failure))
        }
    }

    @Test
    fun `begin refresh exhaustion is classified as stale and terminal`() = runBlocking {
        val staleDao = mockk<SubscriptionGroupDao>()
        val group = SubscriptionGroup(
            id = 80L,
            name = "Stale",
            subscriptionUrl = server.url("/sub").toString(),
        )
        coEvery { staleDao.getById(group.id) } returns group
        coEvery { staleDao.tryBeginRefresh(group.id, group.refreshGeneration, any()) } returns 0
        val updater = RawUpdater(OkHttpClient(), staleDao, profileDao)

        val failure = updater.refresh(group).exceptionOrNull()

        assertNotNull(failure)
        assertFalse(isTransientSubscriptionRefreshFailure(failure))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `transport failures classify network timeouts and TLS errors distinctly`() {
        assertTrue(isTransientSubscriptionRefreshFailure(IOException("connection reset")))
        assertTrue(isTransientSubscriptionRefreshFailure(SocketTimeoutException("timed out")))
        assertTrue(isTransientSubscriptionRefreshFailure(UnknownHostException("DNS failed")))
        assertFalse(isTransientSubscriptionRefreshFailure(SSLHandshakeException("handshake failed")))
        assertFalse(isTransientSubscriptionRefreshFailure(SSLPeerUnverifiedException("unverified peer")))
        assertFalse(isTransientSubscriptionRefreshFailure(IllegalArgumentException("bad URL")))
    }

    @Test
    fun `refresh failures persist timeout DNS body size invalid URL and unknown codes`() = runBlocking {
        val timeoutClient = OkHttpClient.Builder()
            .addInterceptor { throw SocketTimeoutException("timed out") }
            .build()
        assertRefreshCode(timeoutClient, addGroup(), SubscriptionRefreshErrorCode.TIMEOUT)

        val dnsClient = OkHttpClient.Builder()
            .addInterceptor { throw UnknownHostException("DNS failed") }
            .build()
        assertRefreshCode(dnsClient, addGroup(), SubscriptionRefreshErrorCode.DNS)

        server.enqueue(MockResponse().setBody("x").setHeader("Content-Length", 16L * 1024 * 1024 + 1))
        assertRefreshCode(OkHttpClient(), addGroup(), SubscriptionRefreshErrorCode.BODY_TOO_LARGE)

        val invalidUrl = SubscriptionGroup(id = 22L, name = "Invalid", subscriptionUrl = "not a URL")
        groupDao.groups += invalidUrl
        assertRefreshCode(OkHttpClient(), invalidUrl, SubscriptionRefreshErrorCode.INVALID_URL)

        server.enqueue(
            MockResponse().setBody(
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?type=tcp&security=none",
            ),
        )
        val unavailableProfiles = mockk<ProxyProfileDao>()
        coEvery { unavailableProfiles.getAutoCandidatesByGroupId(any(), any()) } throws
            IllegalStateException("profile storage unavailable")
        val unknownUpdater = RawUpdater(OkHttpClient(), groupDao, unavailableProfiles)
        assertRefreshCode(unknownUpdater, addGroup(), SubscriptionRefreshErrorCode.UNKNOWN)
    }

    @Test
    fun `subscription URL validation accepts absolute HTTP URLs only`() {
        assertTrue(isSupportedSubscriptionUrl("  https://subscription.example/sub  "))
        assertTrue(isSupportedSubscriptionUrl("http://127.0.0.1:8080/sub"))
        assertFalse(isSupportedSubscriptionUrl(""))
        assertFalse(isSupportedSubscriptionUrl("not a URL"))
        assertFalse(isSupportedSubscriptionUrl("/relative/path"))
    }

    @Test
    fun `TLS failure diagnostics recognize alternate certificate provider messages`() = runBlocking {
        val failures = listOf(
            SSLHandshakeException("chain validation failed"),
            SSLHandshakeException("trust anchor missing"),
            SSLHandshakeException("PKIX path validation failed"),
            SSLHandshakeException("CertPath expired"),
            SSLHandshakeException("certificate not after date"),
            SSLHandshakeException("handshake").apply { initCause(CertificateException("expired")) },
            SSLHandshakeException("handshake").apply { initCause(CertPathValidatorException()) },
            SSLPeerUnverifiedException("peer not authenticated"),
            SSLPeerUnverifiedException("hostname mismatch"),
        )
        for (error in failures) {
            val client = OkHttpClient.Builder().addInterceptor { throw error }.build()
            val group = addGroup()
            val failure = RawUpdater(client, groupDao, profileDao).refresh(group).exceptionOrNull()
            assertTrue(failure is SSLHandshakeException)
            assertTransportFailure(error, failure.cause)
            assertEquals(SubscriptionRefreshErrorCode.TLS_CERTIFICATE, groupDao.getById(group.id)?.lastRefreshErrorCode)
            assertFalse(isTransientSubscriptionRefreshFailure(failure))
        }
    }

    @Test
    fun `wrapped certificate validation and cancellation errors suppress proxy fallback`() = runBlocking {
        val causes = listOf(CertificateException(), CertPathValidatorException(), CancellationException())
        for (cause in causes) {
            val error = IOException("interrupted", cause)
            val client = OkHttpClient.Builder().addInterceptor { throw error }.build()
            var attempts = 0
            val updater = RawUpdater(
                client,
                groupDao,
                profileDao,
                proxySession = fixedProxy {
                    attempts++
                    null
                },
            )
            val group = addGroup()

            assertTransportFailure(error, updater.refresh(group).exceptionOrNull())
            assertEquals(0, attempts)
            assertEquals(SubscriptionRefreshErrorCode.NETWORK, groupDao.getById(group.id)?.lastRefreshErrorCode)
        }
    }

    @Test
    fun `chunked response cannot bypass subscription size limit`() = runBlocking {
        server.enqueue(MockResponse().setChunkedBody("x".repeat(16 * 1024 * 1024 + 1), 65536))
        val group = addGroup()
        val existing = ProxyProfile(
            id = 8L,
            groupId = group.id,
            name = "Cached",
            beanBlob = byteArrayOf(1),
            protocolType = RawUpdater.PROTOCOL_VLESS,
        )
        profileDao.profiles.add(existing)
        var retries = 0
        val updater = RawUpdater(
            OkHttpClient(),
            groupDao,
            profileDao,
            proxySession = fixedProxy {
                retries++
                null
            },
        )

        assertRefreshCode(updater, group, SubscriptionRefreshErrorCode.BODY_TOO_LARGE)
        assertEquals(0, retries)
        assertEquals(1, server.requestCount)
        assertEquals(listOf(existing), profileDao.profiles)
    }

    @Test
    fun `response charset controls decoding of profile names`() = runBlocking {
        val link = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?type=tcp&security=none#Nord"
        server.enqueue(
            MockResponse()
                .setBody(okio.Buffer().write(link.toByteArray(Charsets.UTF_16LE)))
                .setHeader("Content-Type", "text/plain; charset=UTF-16LE"),
        )
        val result = RawUpdater(OkHttpClient(), groupDao, profileDao).refresh(addGroup())
        assertEquals(1, result.getOrThrow())
        assertEquals("Nord", profileDao.profiles.single().name)
    }

    private fun assertTransportFailure(expected: IOException, actual: Throwable?) {
        val failure = assertNotNull(actual)
        assertEquals(expected.javaClass.name, failure.javaClass.name)
        assertEquals(expected.message, failure.message)
        assertSame(expected, if (failure === expected) failure else failure.cause)
    }

    private fun addGroup(
        id: Long = groupDao.groups.size.toLong() + 1L,
        path: String = "/sub",
    ): SubscriptionGroup = SubscriptionGroup(
        id = id,
        name = "Test $id",
        subscriptionUrl = server.url(path).toString(),
    ).also { groupDao.groups += it }

    private suspend fun assertRefreshCode(
        client: OkHttpClient,
        group: SubscriptionGroup,
        expectedCode: String,
    ) = assertRefreshCode(RawUpdater(client, groupDao, profileDao), group, expectedCode)

    private suspend fun assertRefreshCode(
        updater: RawUpdater,
        group: SubscriptionGroup,
        expectedCode: String,
    ) {
        val result = updater.refresh(group)

        assertTrue(result.isFailure, "${group.name} refresh should fail")
        assertEquals(expectedCode, groupDao.getById(group.id)?.lastRefreshErrorCode)
    }
}
