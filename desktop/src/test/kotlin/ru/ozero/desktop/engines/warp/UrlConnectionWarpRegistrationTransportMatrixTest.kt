package ru.ozero.desktop.engines.warp

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UrlConnectionWarpRegistrationTransportMatrixTest {
    @Test
    fun `cancelling registration disconnects a blocked response before the read timeout`() = runBlocking {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val connection = object : HttpURLConnection(java.net.URI(BASE).toURL()) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getResponseCode(): Int {
                entered.countDown()
                released.await(10, TimeUnit.SECONDS)
                throw IOException("closed")
            }

            override fun disconnect() {
                disconnected.countDown()
                released.countDown()
            }
        }
        val transport = UrlConnectionWarpRegistrationTransport { connection }
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            transport.postJson(BASE, "{}", "test")
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            request.cancel()
            assertTrue(disconnected.await(2, TimeUnit.SECONDS))
        } finally {
            released.countDown()
            request.join()
        }
        assertTrue(request.isCancelled)
    }

    @Test
    fun `posts JSON and closes response and request streams on success`() = runTest {
        val connection = FakeConnection(URL(BASE), response = "payload".toByteArray())
        val result = transport(connection).postJson(BASE, "{\"x\":1}", "agent")

        assertEquals("payload", result.getOrThrow())
        assertEquals("POST", connection.requestMethod)
        assertEquals("application/json", connection.getRequestProperty("Content-Type"))
        assertEquals("application/json", connection.getRequestProperty("Accept"))
        assertEquals("agent", connection.getRequestProperty("User-Agent"))
        assertEquals("{\"x\":1}", connection.written.toString(Charsets.UTF_8.name()))
        assertEquals(12_000, connection.connectTimeout)
        assertEquals(12_000, connection.readTimeout)
        assertFalse(connection.instanceFollowRedirects)
        assertTrue(connection.outputClosed)
        assertTrue(connection.inputClosed)
        assertEquals(1, connection.disconnectCount)
    }

    @Test
    fun `public generator HTTP 503 carries bounded retry metadata`() = runTest {
        val connection = FakeConnection(
            URL("https://warp-gen.cyb-portal.org/api/warp"),
            status = 503,
            retryAfter = "7",
            errorResponse = "{\"retry\":true}".toByteArray(),
        )

        val reply = UrlConnectionWarpRegistrationTransport { connection }
            .postJsonReply(connection.url.toString(), "{}", "agent").getOrThrow()

        assertEquals(503, reply.status)
        assertEquals(7L, reply.retryAfterSeconds)
        assertEquals("{\"retry\":true}", reply.body)
        assertEquals(1, connection.disconnectCount)
    }

    @Test
    fun `generator read timeout is extended while connect timeout stays bounded`() = runTest {
        val connection = FakeConnection(
            URL("https://warp-gen.cyb-portal.org/api/warp"),
            response = "ok".toByteArray(),
        )
        UrlConnectionWarpRegistrationTransport { connection }
            .postJsonReply(connection.url.toString(), "{}", "agent", 75_000).getOrThrow()
        assertEquals(12_000, connection.connectTimeout)
        assertEquals(75_000, connection.readTimeout)
    }

    @Test
    fun `public generator redirects cannot move acknowledgement query off origin`() = runTest {
        val first = FakeConnection(
            URL("https://warp-gen.cyb-portal.org/api/warp?ack=1&deliveryId=opaque"),
            status = 302,
            location = "https://other.example/collect",
        )
        var openedSecondConnection = false

        val result = UrlConnectionWarpRegistrationTransport {
            if (openedSecondConnection) error("unexpected second connection")
            openedSecondConnection = true
            first
        }.getReply(first.url.toString(), "agent")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("unexpected origin"))
        assertEquals(1, first.disconnectCount)
    }

    @Test
    fun `returns failures and disconnects for response status and IO errors`() = runTest {
        val cases = listOf(
            Case("interim status", FakeConnection(URL(BASE), status = 100), "HTTP 100"),
            Case("bad request", FakeConnection(URL(BASE), status = 400), "HTTP 400"),
            Case("server error", FakeConnection(URL(BASE), status = 503), "HTTP 503"),
            Case("response code throws", FakeConnection(URL(BASE), responseCodeFailure = IOException("code")), "code"),
            Case("request output throws", FakeConnection(URL(BASE), outputFailure = IOException("write")), "write"),
            Case("response input throws", FakeConnection(URL(BASE), inputFailure = IOException("read")), "read"),
        )

        cases.forEach { case ->
            val result = transport(case.connection).postJson(BASE, "{}", "agent")
            assertTrue(result.isFailure, case.label)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains(case.message), case.label)
            assertEquals(1, case.connection.disconnectCount, case.label)
        }
    }

    @Test
    fun `rejects oversized declared and streamed responses then disconnects`() = runTest {
        val declared = FakeConnection(URL(BASE), contentLength = DesktopWarpAutoConfig.MAX_RESPONSE_BYTES + 1L)
        val streamed = FakeConnection(
            URL(BASE),
            response = ByteArray(DesktopWarpAutoConfig.MAX_RESPONSE_BYTES + 1),
        )

        listOf(declared, streamed).forEach { connection ->
            val result = transport(connection).postJson(BASE, "{}", "agent")
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("size limit"))
            assertEquals(1, connection.disconnectCount)
        }
        assertFalse(declared.inputOpened)
        assertTrue(streamed.inputClosed)
    }

    @Test
    fun `follows bounded redirects and disconnects each replaced connection`() = runTest {
        val first = FakeConnection(URL(BASE), status = 302, location = "/next")
        val second = FakeConnection(
            URL("https://mirror.example/next"),
            status = 307,
            location = "https://other.example/final",
        )
        val final = FakeConnection(URL("https://other.example/final"), response = "ok".toByteArray())
        val queue = ArrayDeque(listOf(first, second, final))
        val result = UrlConnectionWarpRegistrationTransport { queue.removeFirst() }
            .postJson(BASE, "{}", "agent")

        assertEquals("ok", result.getOrThrow())
        assertEquals(1, first.disconnectCount)
        assertEquals(1, second.disconnectCount)
        assertEquals(1, final.disconnectCount)
    }

    @Test
    fun `ordinary POST rejects the generator before opening a direct or redirected connection`() = runTest {
        for (target in listOf(
            DesktopWarpAutoConfig.CYBERPORTAL_API_URL,
            "https://WARP-GEN.Cyb-Portal.ORG.:443/other?x=1",
            "https://warp-gen.cyb-portal.org:8443/api/generate",
        )) {
            val first = FakeConnection(URL(BASE), status = 302, location = "/next")
            val second = FakeConnection(URL("https://mirror.example/next"), status = 307, location = target)
            val opened = mutableListOf<String>()
            val transport = UrlConnectionWarpRegistrationTransport {
                opened += it.toString()
                if (opened.size == 1) first else second
            }
            assertTrue(transport.postJson(target, "{}", "agent").isFailure)
            assertTrue(opened.isEmpty())
            val result = transport.postJson(BASE, "{}", "agent")
            assertTrue(result.isFailure)
            assertEquals(listOf(BASE, second.url.toString()), opened)
            assertEquals(1, first.disconnectCount)
            assertEquals(1, second.disconnectCount)
        }
    }

    @Test
    fun `redirect failures cover missing invalid and excessive targets`() = runTest {
        val cases = listOf(
            Case("missing location", FakeConnection(URL(BASE), status = 301), "did not include a target"),
            Case(
                "missing redirect host",
                FakeConnection(URL(BASE), status = 302, location = "https:/next"),
                "insecure or invalid",
            ),
            Case(
                "insecure target",
                FakeConnection(URL(BASE), status = 302, location = "http://evil.example/x"),
                "insecure or invalid",
            ),
            Case(
                "credential target",
                FakeConnection(URL(BASE), status = 303, location = "https://user@evil.example/x"),
                "insecure or invalid",
            ),
            Case(
                "fragment target",
                FakeConnection(URL(BASE), status = 308, location = "https://evil.example/x#fragment"),
                "insecure or invalid",
            ),
        )
        cases.forEach { case ->
            val result = transport(case.connection).postJson(BASE, "{}", "agent")
            assertTrue(result.isFailure, case.label)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains(case.message), case.label)
            assertEquals(1, case.connection.disconnectCount, case.label)
        }

        val redirects = (0..3).map { FakeConnection(URL(BASE), status = 302, location = "/again") }
        val queue = ArrayDeque(redirects)
        val tooMany = UrlConnectionWarpRegistrationTransport { queue.removeFirst() }.postJson(BASE, "{}", "agent")
        assertTrue(tooMany.isFailure)
        assertTrue(tooMany.exceptionOrNull()?.message.orEmpty().contains("too many times"))
        redirects.forEach { assertEquals(1, it.disconnectCount) }
    }

    @Test
    fun `rejects invalid initial target without opening a connection`() = runTest {
        var opened = false
        val transport = UrlConnectionWarpRegistrationTransport {
            opened = true
            FakeConnection(it)
        }
        listOf("http://mirror.example/api/warp", "https:/missing-host")
            .forEach { url -> assertTrue(transport.postJson(url, "{}", "agent").isFailure) }
        assertFalse(opened)
    }

    @Test
    fun `cancellation while opening the connection disconnects the late result without sending a body`() = runBlocking {
        val opening = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val writes = AtomicInteger()
        val transport = UrlConnectionWarpRegistrationTransport { url ->
            opening.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = closed.countDown()
                override fun getOutputStream() = ByteArrayOutputStream().also { writes.incrementAndGet() }
            }
        }
        val request = launch(start = CoroutineStart.UNDISPATCHED) { transport.postJson(BASE, "{}", "agent") }
        try {
            assertTrue(opening.await(3, TimeUnit.SECONDS))
            request.cancel()
        } finally {
            resume.countDown()
            request.join()
        }
        assertTrue(request.isCancelled)
        assertTrue(closed.await(3, TimeUnit.SECONDS))
        assertEquals(0, writes.get())
    }

    @Test
    fun `cancellation while reading redirect metadata never posts to a second mirror`() = runBlocking {
        val readingLocation = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val opens = AtomicInteger()
        val transport = UrlConnectionWarpRegistrationTransport { url ->
            opens.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 307
                override fun getHeaderField(name: String): String {
                    check(name == "Location")
                    readingLocation.countDown()
                    check(disconnected.await(5, TimeUnit.SECONDS))
                    finished.countDown()
                    return "/next"
                }

                override fun disconnect() = disconnected.countDown()
            }
        }
        val request = launch(start = CoroutineStart.UNDISPATCHED) { transport.postJson(BASE, "{}", "agent") }
        try {
            assertTrue(readingLocation.await(3, TimeUnit.SECONDS))
            request.cancel()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
        } finally {
            disconnected.countDown()
            request.join()
        }
        assertTrue(request.isCancelled)
        assertEquals(1, opens.get())
    }

    private fun transport(connection: FakeConnection) = UrlConnectionWarpRegistrationTransport { connection }

    private data class Case(val label: String, val connection: FakeConnection, val message: String)

    private class FakeConnection(
        url: URL,
        private val status: Int = 200,
        private val location: String? = null,
        private val response: ByteArray = ByteArray(0),
        private val errorResponse: ByteArray = ByteArray(0),
        private val retryAfter: String? = null,
        private val contentLength: Long? = null,
        private val responseCodeFailure: IOException? = null,
        private val outputFailure: IOException? = null,
        private val inputFailure: IOException? = null,
    ) : HttpURLConnection(url) {
        val written = ByteArrayOutputStream()
        var outputClosed = false
        var inputClosed = false
        var inputOpened = false
        var disconnectCount = 0

        override fun getOutputStream(): java.io.OutputStream = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                outputFailure?.let { throw it }
                super.write(b, off, len)
                written.write(b, off, len)
            }

            override fun close() {
                outputClosed = true
                super.close()
            }
        }

        override fun getInputStream(): InputStream {
            inputOpened = true
            inputFailure?.let { throw it }
            return object : ByteArrayInputStream(response) {
                override fun close() {
                    inputClosed = true
                    super.close()
                }
            }
        }

        override fun getResponseCode(): Int {
            responseCodeFailure?.let { throw it }
            return status
        }

        override fun getHeaderField(name: String?): String? = when (name) {
            "Location" -> location
            "Retry-After" -> retryAfter
            "Content-Length" -> contentLength?.toString()
            else -> null
        }

        override fun getErrorStream(): InputStream = ByteArrayInputStream(errorResponse)

        override fun disconnect() {
            disconnectCount++
        }
        override fun usingProxy() = false
        override fun connect() = Unit
    }

    private companion object {
        const val BASE = "https://mirror.example/api/warp"
    }
}
