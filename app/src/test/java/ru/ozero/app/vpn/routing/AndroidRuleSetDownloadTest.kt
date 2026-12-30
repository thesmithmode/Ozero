package ru.ozero.app.vpn.routing

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.commondns.DohResolver
import ru.ozero.commondns.DohResult
import ru.ozero.enginescore.VpnSocketProtectorHolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.Socket
import java.net.UnknownHostException
import javax.net.SocketFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AndroidRuleSetDownloadTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `streaming download enforces its limit before writing excess bytes`() {
        fun input(size: Int): InputStream = object : InputStream() {
            var remaining = size

            override fun read(): Int {
                if (remaining == 0) return -1
                remaining--
                return 0
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0) return -1
                val count = minOf(remaining, length)
                buffer.fill(0, offset, offset + count)
                remaining -= count
                return count
            }
        }
        var written = 0
        val output = object : OutputStream() {
            override fun write(value: Int) {
                written++
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                written += length
            }
        }
        copyRuleSet(input(AndroidRuleSetStore.MAX_RULE_SET_BYTES), output)
        assertEquals(AndroidRuleSetStore.MAX_RULE_SET_BYTES, written)
        written = 0
        assertFailsWith<IllegalStateException> {
            copyRuleSet(input(AndroidRuleSetStore.MAX_RULE_SET_BYTES + 1), output)
        }
        assertEquals(AndroidRuleSetStore.MAX_RULE_SET_BYTES, written)
    }

    @Test
    fun `download refuses unencrypted URLs before creating a destination`() {
        val destination = File(directory, "download.srs")
        for (url in listOf("http://example.org/rules", "file:///tmp/rules", "HTTPS://example.org/rules")) {
            assertFailsWith<IllegalArgumentException> { downloadRuleSet(url, destination, 1000) }
            assertFalse(destination.exists())
        }
    }

    @Test
    fun `resolver accepts numeric answers and fails closed on invalid or missing addresses`() {
        val owner = Class.forName("ru.ozero.app.vpn.routing.AndroidRuleSetStoreKt")
        fun dns(name: String): Dns = owner.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(null) as Dns
        }
        val bootstrap = dns("bootstrapDns")
        assertEquals(listOf("1.1.1.1", "1.0.0.1"), bootstrap.lookup("cloudflare-dns.com").map { it.hostAddress })
        assertFailsWith<UnknownHostException> { bootstrap.lookup("example.org") }

        mockkConstructor(DohResolver::class)
        try {
            var ipv4: DohResult = DohResult.Ok(
                listOf("192.0.2.1", "::1", "1.2.3", "256.1.2.3", "-1.2.3.4", "x.2.3.4"),
            )
            var ipv6: DohResult = DohResult.Failure("missing")
            coEvery { anyConstructed<DohResolver>().resolve(any()) } answers { ipv4 }
            coEvery { anyConstructed<DohResolver>().resolveAAAA(any()) } answers { ipv6 }
            val resolver = dns("ruleSetDns")
            val addresses = resolver.lookup("example.org")
            assertEquals(2, addresses.size)
            assertEquals("192.0.2.1", addresses.first().hostAddress)
            assertTrue(addresses.last().isLoopbackAddress)
            ipv4 = DohResult.Failure("no A")
            ipv6 = DohResult.Ok(listOf("2001:db8::1"))
            assertTrue(resolver.lookup("example.org").single() is Inet6Address)
            ipv6 = DohResult.Ok(listOf("1.2.3", "256.1.2.3", "2001:db8::invalid"))
            assertFailsWith<UnknownHostException> { resolver.lookup("example.org") }
            ipv6 = DohResult.Failure("no AAAA")
            assertFailsWith<UnknownHostException> { resolver.lookup("example.org") }
        } finally {
            unmockkConstructor(DohResolver::class)
        }
    }

    @Test
    fun `socket factory refuses unprotected sockets and hostnames`() {
        val factory = Class.forName("ru.ozero.app.vpn.routing.RuleSetSocketFactory")
            .getDeclaredField("INSTANCE").let {
                it.isAccessible = true
                it.get(null) as SocketFactory
            }
        mockkObject(VpnSocketProtectorHolder)
        try {
            every { VpnSocketProtectorHolder.isBound() } returns false
            factory.createSocket().use { assertFalse(it.isClosed) }
            every { VpnSocketProtectorHolder.isBound() } returns true
            var attempted: Socket? = null
            every { VpnSocketProtectorHolder.protectSocket(any()) } answers {
                attempted = firstArg()
                false
            }
            assertFailsWith<java.io.IOException> { factory.createSocket() }
            assertTrue(assertNotNull(attempted).isClosed)
            every { VpnSocketProtectorHolder.protectSocket(any()) } returns true
            factory.createSocket().use { assertFalse(it.isClosed) }
            assertFailsWith<java.io.IOException> { factory.createSocket("example.org", 443) }
        } finally {
            unmockkObject(VpnSocketProtectorHolder)
        }
    }

    @Test
    fun `download checks response and size before publishing bytes`() {
        val client = mockk<OkHttpClient>()
        val call = mockk<Call>()
        val request = Request.Builder().url("https://example.org/rules.srs").build()
        fun response(code: Int, body: ResponseBody?): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body)
            .build()
        every { client.newCall(any()) } returns call
        every { call.timeout() } returns Timeout()
        val destination = File(directory, "download.srs")
        every { call.execute() } answers { response(503, "unavailable".toResponseBody()) }
        assertFailsWith<IllegalStateException> { downloadRuleSet(request.url.toString(), destination, 1000, client) }
        assertFalse(destination.exists())

        every { call.execute() } answers { response(200, null) }
        assertFailsWith<IllegalStateException> { downloadRuleSet(request.url.toString(), destination, 1000, client) }
        assertFalse(destination.exists())

        val oversized = mockk<ResponseBody>(relaxed = true)
        every { oversized.contentLength() } returns AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong() + 1
        every { call.execute() } answers { response(200, oversized) }
        assertFailsWith<IllegalStateException> { downloadRuleSet(request.url.toString(), destination, 1000, client) }
        assertFalse(destination.exists())

        val bytes = testRuleSetBytes()
        every { call.execute() } answers { response(200, bytes.toResponseBody()) }
        downloadRuleSet(request.url.toString(), destination, 1000, client)
        assertContentEquals(bytes, destination.readBytes())
    }
}
