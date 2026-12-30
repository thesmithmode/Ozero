package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnSecureHttpTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `public source is pinned to its documented endpoint and public DNS answers`() {
        val url = java.net.URI(GfVpnPublicSource.URL)
        assertTrue(publicSourceRedirectAllowed(url))
        assertTrue(publicSourceRedirectAllowed(URI("https://warp-gen.cyb-portal.org/CP-002")))
        assertTrue(publicSourceRedirectAllowed(URI(GfVpnPublicSource.CYBERPORTAL_CATALOG_URL)))
        listOf(
            "http://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub",
            "https://localhost/Pawdroid/Free-servers/main/sub",
            "https://raw.githubusercontent.com:444/Pawdroid/Free-servers/main/sub",
            "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub?token=secret",
            "https://raw.githubusercontent.com/other/repository/main/sub",
            "https://warp-gen.cyb-portal.org/CP-002?token=secret",
            "https://warp-gen.cyb-portal.org/other",
            "https://warp-gen.cyb-portal.org:444/CP-002",
        ).forEach { assertFalse(publicSourceRedirectAllowed(java.net.URI(it))) }
        val dns = publicSourceDns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(
                java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
                java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)),
            )
        })
        assertEquals(listOf("8.8.8.8"), dns.lookup("raw.githubusercontent.com").map { it.hostAddress })
        assertThrows(java.net.UnknownHostException::class.java) { dns.lookup("localhost") }
        val localOnly = publicSourceDns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        })
        assertThrows(java.net.UnknownHostException::class.java) { localOnly.lookup("raw.githubusercontent.com") }
        val portalDns = publicSourceDns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4)))
        })
        assertEquals("8.8.4.4", portalDns.lookup("warp-gen.cyb-portal.org").single().hostAddress)
        assertThrows(java.net.UnknownHostException::class.java) { portalDns.lookup("untrusted.example") }
    }

    @Test
    fun `chunked response is bounded even when content length is unknown`() {
        MockWebServer().use { server ->
            val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 4)
            server.enqueue(MockResponse().setChunkedBody("12345", 2))
            val failure = assertThrows(IOException::class.java) {
                transport.get(server.url("/").toUri(), emptyMap(), false)
            }
            assertEquals("Ответ источника слишком большой", failure.cause?.message)
            server.enqueue(MockResponse().setChunkedBody("1234", 2))
            assertEquals("1234", transport.get(server.url("/").toUri(), emptyMap(), false))
        }
    }

    @Test
    fun `same origin redirect retains credentials and rejects error response`() {
        MockWebServer().use { server ->
            val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100)
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/next"))
            server.enqueue(MockResponse().setResponseCode(403).setBody("denied"))
            val failure = assertThrows(IOException::class.java) {
                transport.get(server.url("/").toUri(), mapOf("apikey" to "secret"), false)
            }
            assertEquals("Сервер ответил HTTP 403", failure.cause?.message)
            assertEquals("secret", server.takeRequest().getHeader("apikey"))
            val redirected = server.takeRequest()
            assertEquals("/next", redirected.path)
            assertEquals("secret", redirected.getHeader("apikey"))
        }
    }

    @Test
    fun `numeric IPv4 and IPv6 never reach the DNS resolver`() {
        val names = mutableListOf<String>()
        val dns = gfVpnBootstrapDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                names += hostname
                return listOf(loopback)
            }
        })
        assertEquals(loopback, dns.lookup("127.0.0.1").single())
        assertEquals(InetAddress.getByName("::1"), dns.lookup("::1").single())
        assertThrows(UnknownHostException::class.java) { dns.lookup("999.0.0.1") }
        assertTrue(names.isEmpty())
        assertEquals(listOf(loopback), dns.lookup("source.example"))
        assertEquals(listOf("source.example"), names)
    }

    @Test
    fun `requests use injected DNS and the selected address family`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("nodes"))
            val modes = mutableListOf<Boolean>()
            val names = mutableListOf<String>()
            val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100) { ipv6Enabled, _ ->
                modes += ipv6Enabled
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        names += hostname
                        return listOf(loopback)
                    }
                }
            }
            val uri = URI("http://localhost:${server.port}/sub")
            assertEquals("nodes", transport.get(uri, mapOf("apikey" to "key"), false))
            assertEquals(listOf(false), modes)
            assertEquals(listOf("localhost"), names)
            val request = server.takeRequest()
            assertEquals("key", request.getHeader("apikey"))
            assertTrue(request.getHeader("User-Agent")!!.contains("v2rayNG"))
        }
    }

    @Test
    fun `DNS failure never falls back to system resolver`() {
        var calls = 0
        val transport = GfVpnSecureHttp(Duration.ofSeconds(2), 100) { _, _ ->
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    calls++
                    throw UnknownHostException("unavailable")
                }
            }
        }
        assertThrows(IOException::class.java) { transport.get(URI("https://source.example/sub"), emptyMap(), false) }
        assertEquals(1, calls)
        assertThrows(IOException::class.java) { transport.get(URI("http://[::1]:1/"), emptyMap(), false) }
    }

    @Test
    fun `redirect strips credentials on origin change and body is bounded`() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                second.enqueue(MockResponse().setBody("ok"))
                first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", second.url("/next")))
                val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 2)
                assertEquals("ok", transport.get(first.url("/").toUri(), mapOf("apikey" to "secret"), false))
                assertEquals("secret", first.takeRequest().getHeader("apikey"))
                assertEquals(null, second.takeRequest().getHeader("apikey"))
                first.enqueue(MockResponse().setBody("large"))
                assertThrows(IOException::class.java) { transport.get(first.url("/").toUri(), emptyMap(), false) }
                first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://remote.example/"))
                assertThrows(IllegalArgumentException::class.java) {
                    transport.get(first.url("/").toUri(), emptyMap(), false)
                }
            }
        }
    }

    @Test
    fun `credentials stay removed when a redirect returns to the original origin`() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", second.url("/away")))
                second.enqueue(MockResponse().setResponseCode(307).setHeader("Location", first.url("/back")))
                first.enqueue(MockResponse().setBody("ok"))
                val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100)
                val headers = mapOf("apikey" to "secret", "Authorization" to "Bearer token")
                assertEquals("ok", transport.get(first.url("/").toUri(), headers, false))
                val original = first.takeRequest(5, TimeUnit.SECONDS)!!
                val away = second.takeRequest(5, TimeUnit.SECONDS)!!
                val returned = first.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("secret", original.getHeader("apikey"))
                assertEquals("Bearer token", original.getHeader("Authorization"))
                for (request in listOf(away, returned)) {
                    assertEquals(null, request.getHeader("apikey"))
                    assertEquals(null, request.getHeader("Authorization"))
                }
                assertEquals("/back", returned.path)
            }
        }
    }

    @Test
    fun `cross origin redirect keeps only exact no-cache directive`() {
        for (directive in listOf("no-cache", "no-cache, private")) {
            MockWebServer().use { first ->
                MockWebServer().use { second ->
                    first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", second.url("/next")))
                    second.enqueue(MockResponse().setBody("ok"))
                    val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100)
                    val headers = mapOf("Cache-Control" to directive, "Authorization" to "Bearer token")
                    assertEquals("ok", transport.get(first.url("/").toUri(), headers, false))
                    first.takeRequest()
                    val redirected = second.takeRequest()
                    assertEquals(
                        if (directive == "no-cache") directive else null,
                        redirected.getHeader("Cache-Control"),
                    )
                    assertEquals(null, redirected.getHeader("Authorization"))
                }
            }
        }
    }

    @Test
    fun `invalid limits are rejected before creating a request`() {
        for (timeout in listOf(Duration.ZERO, Duration.ofMillis(-1))) {
            assertThrows(IllegalArgumentException::class.java) { GfVpnSecureHttp(timeout, 100) }
        }
        for (maxBytes in listOf(0, -1, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { GfVpnSecureHttp(Duration.ofSeconds(1), maxBytes) }
        }
    }

    @Test
    fun `redirect without a location and redirect loops fail closed`() {
        MockWebServer().use { server ->
            val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100)
            server.enqueue(MockResponse().setResponseCode(302))
            val missing = assertThrows(IOException::class.java) {
                transport.get(server.url("/").toUri(), emptyMap(), false)
            }
            assertEquals("Нет адреса перенаправления", missing.message)
            repeat(21) { server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next")) }
            val loop = assertThrows(IOException::class.java) {
                transport.get(server.url("/").toUri(), emptyMap(), false)
            }
            assertEquals("Слишком много перенаправлений", loop.message)
            assertEquals(22, server.requestCount)
        }
    }

    @Test
    fun `HTTPS redirects cannot downgrade to HTTP`() {
        val transport = GfVpnSecureHttp(Duration.ofSeconds(1), 100)
        val secure = URI("https://source.example/")
        transport.checkRedirectScheme(secure, URI("https://other.example/"))
        val failure = assertThrows(IOException::class.java) {
            transport.checkRedirectScheme(secure, URI("http://source.example/"))
        }
        assertEquals("Небезопасное перенаправление", failure.message)
    }

    @Test
    fun `deadline covers all redirects`() {
        MockWebServer().use { server ->
            repeat(3) {
                server.enqueue(
                    MockResponse().setResponseCode(302).setHeader("Location", "/next")
                        .setHeadersDelay(250, TimeUnit.MILLISECONDS),
                )
            }
            val transport = GfVpnSecureHttp(Duration.ofMillis(400), 100)
            assertThrows(IOException::class.java) { transport.get(server.url("/").toUri(), emptyMap(), false) }
            assertTrue(server.requestCount < 3)
        }
    }

    @Test
    fun `deadline cancels outstanding secure DNS`() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val transport = GfVpnSecureHttp(Duration.ofSeconds(2), 100) { _, cancellation ->
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    cancellation.register { cancelled.countDown() }
                    entered.countDown()
                    cancelled.await(5, TimeUnit.SECONDS)
                    throw UnknownHostException("cancelled")
                }
            }
        }
        assertThrows(IOException::class.java) { transport.get(URI("https://source.example/"), emptyMap(), false) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `interrupt cancels a pending request and preserves interrupt status`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val interrupted = AtomicReference(false)
        val transport = GfVpnSecureHttp(Duration.ofSeconds(5), 100) { _, cancellation ->
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    cancellation.register {
                        cancelled.countDown()
                        release.countDown()
                    }
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw UnknownHostException("cancelled")
                }
            }
        }
        val thread = Thread {
            try {
                transport.get(URI("https://source.example/"), emptyMap(), false)
            } catch (error: Throwable) {
                failure.set(error)
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        }
        try {
            thread.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            thread.interrupt()
            thread.join(5000)
            assertFalse(thread.isAlive)
            assertTrue(failure.get() is IOException)
            assertTrue(interrupted.get())
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            thread.interrupt()
        }
    }
}
