package ru.ozero.desktop.settings

import java.lang.reflect.Proxy
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class DesktopSubscriptionClientTest {
    @Test
    fun `secure factory rejects an unverified hostname`() {
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(
            """
            -----BEGIN CERTIFICATE-----
            MIIBpTCCAUugAwIBAgIUD+jP6MILrSqwb8Z9Ju6YOE2gQ3MwCgYIKoZIzj0EAwIw
            GjEYMBYGA1UEAwwPZml4dHVyZS5leGFtcGxlMB4XDTI3MDEwMjExNTg0MFoXDTM2
            MTIzMDExNTg0MFowGjEYMBYGA1UEAwwPZml4dHVyZS5leGFtcGxlMFkwEwYHKoZI
            zj0CAQYIKoZIzj0DAQcDQgAERYC0mpm3eGT6VrUaHQ6LwE+cYa39F7n3zMOjfIV8
            txi0o23CfbFLArOJBMTS0VFVvsTu0mqe7IDzpbDncRVWQqNvMG0wHQYDVR0OBBYE
            FIxhPmIsmaZ8z4Imz70jFyy/KMe6MB8GA1UdIwQYMBaAFIxhPmIsmaZ8z4Imz70j
            Fyy/KMe6MA8GA1UdEwEB/wQFMAMBAf8wGgYDVR0RBBMwEYIPZml4dHVyZS5leGFt
            cGxlMAoGCCqGSM49BAMCA0gAMEUCIQDiBQa9hjQRhcN1OVBvri4zgXtGOKn3kjDY
            vVrOWlut/AIgT9Gxlc41W7kVm3uqCqmSiHR4xK/vwPyD7SQBeLFKvsw=
            -----END CERTIFICATE-----
            """.trimIndent().byteInputStream(),
        )
        val session = Proxy.newProxyInstance(
            SSLSession::class.java.classLoader,
            arrayOf(SSLSession::class.java),
        ) { _, method, _ ->
            check(method.name == "getPeerCertificates")
            arrayOf(certificate)
        } as SSLSession
        val verifier = DesktopSubscriptionClient.buildSecureClient().hostnameVerifier
        assertTrue(verifier.verify("fixture.example", session))
        assertFalse(verifier.verify("example.org", session))
    }

    @Test
    fun `cancellation during confirmation preserves the working profiles`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val links = ('a'..'c').map { node ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$node.example:443?encryption=none"
            }
            server.enqueue(MockResponse().setBody(links.joinToString("\n")))
            server.enqueue(MockResponse().setBody(links.take(2).joinToString("\n")))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group)
            val originalIds = initial.profiles.map { it.id }
            val refresh = async(Dispatchers.IO) { client.refreshCandidatePool(initial, System.currentTimeMillis()) }
            try {
                val requests = withContext(Dispatchers.IO) {
                    List(3) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                }
                refresh.cancel()
                assertFailsWith<CancellationException> { refresh.await() }
                assertEquals(listOf(null, null, "no-cache"), requests.map { it.getHeader("Cache-Control") })
                assertEquals(originalIds, initial.profiles.map { it.id })
            } finally {
                refresh.cancel()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `confirmation rejects changed SNI in the repeated response`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = (0 until 3).map { index ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443" +
                    "?encryption=none&security=tls&sni=old.example"
            }
            val first = links.take(2).map { it.replace("old.example", "first.example") }
            val second = first.map { it.replace("first.example", "second.example") }
            listOf(links, first, second).forEach {
                server.enqueue(MockResponse().setBody(it.joinToString("\n")))
            }
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group)
            assertThrows(DesktopSubscriptionRefreshException::class.java) { client.refresh(initial) }
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `short prefix with changed SNI requires a matching confirmation`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = (0 until 3).map { index ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443" +
                    "?encryption=none&security=tls&sni=old.example"
            }
            val prefix = links.take(2).map { it.replace("old.example", "new.example") }
            listOf(links, prefix, prefix.take(1)).forEach {
                server.enqueue(MockResponse().setBody(it.joinToString("\n")))
            }
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group)
            assertThrows(DesktopSubscriptionRefreshException::class.java) { client.refresh(initial) }
            assertEquals(3, server.requestCount)
            assertEquals(3, initial.profiles.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `expired subscription clears profiles even with empty or unsupported response`() {
        val server = MockWebServer()
        server.start()
        try {
            val valid = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?encryption=none"
            val unsupported = valid.replace("encryption=none", "encryption=custom")
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            listOf("", unsupported, "x".repeat(8 * 1024 * 1024 + 1)).forEach { body ->
                server.enqueue(MockResponse().setBody(valid))
                server.enqueue(MockResponse().addHeader("Subscription-Userinfo", "expire=1").setBody(body))
                val initial = client.refresh(group, now = 2_000)
                val expired = client.refresh(initial, now = 2_000)
                assertEquals(0, expired.profiles.size)
                assertEquals(1L, expired.expiryDate)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `expiration in confirmation takes precedence over a differing snapshot`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = (0 until 3).map { index ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=none"
            }
            server.enqueue(MockResponse().setBody(links.joinToString("\n")))
            server.enqueue(MockResponse().setBody(links.take(2).joinToString("\n")))
            server.enqueue(
                MockResponse().addHeader("Subscription-Userinfo", "expire=1").setBody(links.first()),
            )
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group, now = 2_000)
            assertEquals(0, client.refresh(initial, now = 2_000).profiles.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `short prefix requires a matching independent response before replacement`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = (0 until 772).map { index ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=none#Node$index"
            }
            listOf(links, links.take(12), links.take(11), links.take(12), links.take(12), links.take(12)).forEach {
                server.enqueue(MockResponse().setBody(it.joinToString("\n")))
            }
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val client = DesktopSubscriptionClient()
            val initial = client.refresh(group)
            assertEquals(50, initial.profiles.size)
            assertThrows(DesktopSubscriptionRefreshException::class.java) { client.refresh(initial) }
            val confirmed = client.refresh(initial)
            assertEquals(12, confirmed.profiles.size)
            assertEquals(12, client.refresh(confirmed).profiles.size)
            assertEquals(6, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh finds a supported profile after unsupported entries`() {
        val server = MockWebServer()
        server.start()
        try {
            val unsupported = (0..50).map { index ->
                "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=custom"
            }
            val valid = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?encryption=none#Valid"
            server.enqueue(MockResponse().setBody(unsupported.plus(valid).joinToString("\n")))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Test", url = server.url("/sub").toString())
            val updated = DesktopSubscriptionClient().refresh(group)
            assertEquals(listOf("Valid"), updated.profiles.map { it.name })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh parses a supported VLESS server and subscription quota`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = "vless://00000000-0000-4000-8000-000000000000@node.example:443?" +
                "encryption=none&security=tls&sni=node.example#Primary"
            server.enqueue(
                MockResponse()
                    .addHeader("Subscription-Userinfo", "upload=10; download=20; total=100; expire=123456")
                    .setBody(Base64.getEncoder().encodeToString(links.toByteArray())),
            )
            val group = DesktopSubscriptionGroup(
                id = "sub-a",
                name = "Primary",
                url = server.url("/sub").toString(),
            )

            val updated = DesktopSubscriptionClient().refresh(group, now = 99_000L)

            assertEquals(99_000L, updated.lastUpdated)
            assertEquals(1, updated.serverCount)
            assertEquals(1, updated.profiles.size)
            assertEquals(30L, updated.bytesUsed)
            assertEquals(70L, updated.bytesRemaining)
            assertEquals(123_456L, updated.expiryDate)
            val profile = SingboxDesktopProfile.parse(updated.profiles.single().profileJson)
            assertEquals(10_818, profile.socksPort)
            assertEquals(listOf("node.example"), profile.upstreamHosts)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh reports no supported profiles instead of retaining an empty result`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("not a subscription"))
            val group = DesktopSubscriptionGroup(id = "sub-a", name = "Primary", url = server.url("/sub").toString())

            val failure = assertThrows(DesktopSubscriptionRefreshException::class.java) {
                DesktopSubscriptionClient().refresh(group)
            }

            assertEquals("no_profiles", failure.errorCode)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `refresh bounds the number of persisted subscription servers`() {
        val server = MockWebServer()
        server.start()
        try {
            val links = (0..50).joinToString("\n") { index ->
                "vless://00000000-0000-4000-8000-000000000000@node$index.example:443" +
                    "?encryption=none&security=tls&sni=node$index.example#Node$index"
            }
            server.enqueue(MockResponse().setBody(Base64.getEncoder().encodeToString(links.toByteArray())))
            val group = DesktopSubscriptionGroup(
                id = "sub-a",
                name = "Primary",
                url = server.url("/sub").toString(),
            )

            val updated = DesktopSubscriptionClient().refresh(group)

            assertEquals(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP, updated.profiles.size)
        } finally {
            server.shutdown()
        }
    }
}
