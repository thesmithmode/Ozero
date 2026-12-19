package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpstreamResolutionDeadlineTest {
    private val address = "192.0.2.1"
    private val host = "entry.example"

    @Test
    fun `executor cancellation is fatal only for required hostnames`() {
        val workers = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, SynchronousQueue()) { task, _ ->
            (task as Future<*>).cancel(false)
        }.apply { shutdown() }
        val resolver = UpstreamBypassResolver(
            scopedLookup = { _, _ -> error("Cancelled tasks must not run") },
            executor = workers,
        )

        val failure = assertThrows(RouteConfigurationException::class.java) { resolver.resolve(listOf(host)) }
        assertTrue(failure.cause is CancellationException)
        assertEquals(listOf("$address/32"), resolver.resolve(listOf(address), listOf(host)))
    }

    @Test
    fun `failed cancellation callback cannot mask a timeout or discard a required route`() {
        val gate = CountDownLatch(1)
        val attempts = AtomicInteger()
        val resolver = UpstreamBypassResolver(
            lookup = {
                gate.await()
                emptyArray()
            },
            totalTimeoutMillis = 50,
            cancelPending = {
                attempts.incrementAndGet()
                throw IOException("Cancellation failed")
            },
        )

        try {
            val failure = assertThrows(RouteConfigurationException::class.java) { resolver.resolve(listOf(host)) }
            assertTrue(failure.cause is TimeoutException)
            assertEquals(listOf("$address/32"), resolver.resolve(listOf(address), listOf(host)))
            assertEquals(2, attempts.get())
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun `unavailable worker capacity fails required lookups but keeps explicit routes for optional names`() {
        val workers = Executors.newSingleThreadExecutor().apply { shutdown() }
        val resolver = UpstreamBypassResolver(
            scopedLookup = { _, _ -> error("Worker must reject the submission") },
            executor = workers,
        )
        val failure = assertThrows(RouteConfigurationException::class.java) { resolver.resolve(listOf(host)) }
        assertEquals("Secure upstream DNS is at capacity", failure.message)
        assertTrue(failure.cause is RejectedExecutionException)
        assertEquals(listOf("$address/32"), resolver.resolve(listOf(address), listOf(host)))
    }

    @Test
    fun `deadline reached while scheduling cancels queued DNS without dropping numeric routes`() {
        val workers = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        val lookups = AtomicInteger()
        workers.submit { gate.await() }
        try {
            var now = 0L
            val resolver = UpstreamBypassResolver(
                scopedLookup = { _, _ ->
                    lookups.incrementAndGet()
                    emptyArray()
                },
                totalTimeoutMillis = 1,
                executor = workers,
                nanoTime = { now.also { now += TimeUnit.MILLISECONDS.toNanos(1) } },
            )
            val failure = assertThrows(RouteConfigurationException::class.java) { resolver.resolve(listOf(host)) }
            assertTrue(failure.cause is TimeoutException)
            assertEquals("Upstream DNS resolution exceeded its total deadline", failure.cause?.message)
            assertEquals(
                listOf("192.0.2.1/32", "192.0.2.2/32"),
                resolver.resolve(listOf(address), listOf(host, "192.0.2.2")),
            )
        } finally {
            gate.countDown()
            workers.shutdown()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(0, lookups.get())
    }

    @Test
    fun `maximum normalized name survives while oversized names and invalid port syntax stay out of DNS`() {
        val resolved = mutableListOf<String>()
        val resolver = UpstreamBypassResolver(lookup = {
            resolved += it
            arrayOf(InetAddress.getByAddress(byteArrayOf(-64, 0, 2, 1)))
        })
        val longest = List(3) { "a".repeat(63) }.joinToString(".") + "." + "b".repeat(61)
        val invalid = listOf(longest + "x", "edge:port", "edge:443", "edge。")
        for (name in invalid) {
            assertThrows(IllegalArgumentException::class.java) { resolver.resolve(listOf(name)) }
        }
        assertEquals(listOf("$address/32"), resolver.resolve(listOf("$longest."), invalid))
        assertEquals(listOf("$longest."), resolved)
    }

    @Test
    fun `a cancellation callback can detach another pending listener before dispatch`() {
        val scope = UpstreamDnsCancellation()
        val actions = mutableListOf<String>()
        lateinit var second: () -> Unit
        val first: () -> Unit = {
            actions += "first"
            scope.unregister(second)
        }
        second = {
            actions += "second"
            scope.unregister(first)
        }
        scope.register(first)
        scope.register(second)
        scope.cancel()
        scope.cancel()
        assertEquals(1, actions.size)
        scope.register { actions += "late" }
        assertEquals("late", actions.last())
    }

    @Test
    fun `interrupt before DNS encoding skips the call and a later interrupt cancels it`() {
        val cancelledCalls = mutableListOf<Boolean>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            cancelledCalls += chain.call().isCanceled()
            throw IOException("Cancelled at the local interceptor")
        }.build()
        for (beforeQuery in listOf(true, false)) {
            val scope = UpstreamDnsCancellation()
            var cancelled = false
            scope.register { cancelled = true }
            val resolver = DnsOverHttpsUpstreamResolver(
                client = client,
                transactionId = {
                    Thread.currentThread().interrupt()
                    42
                },
            )
            try {
                if (beforeQuery) Thread.currentThread().interrupt()
                if (beforeQuery) {
                    assertThrows(IllegalStateException::class.java) { resolver.lookup(host, scope) }
                    assertFalse(cancelled)
                    assertTrue(cancelledCalls.isEmpty())
                } else {
                    assertThrows(IOException::class.java) { resolver.lookup(host, scope) }
                    assertTrue(cancelled)
                }
            } finally {
                Thread.interrupted()
            }
        }
        assertEquals(listOf(true), cancelledCalls)
    }

    @Test
    fun `missing and incorrect DoH media types fail before decoding the body`() {
        for (type in listOf(null, "text/dns-message", "application/json")) {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(byteArrayOf(1).toResponseBody(type?.toMediaType()))
                    .build()
            }.build()
            val resolver = DnsOverHttpsUpstreamResolver(client = client)
            val failure = assertThrows(IllegalArgumentException::class.java) { resolver.lookup(host) }
            assertEquals("Secure upstream DNS returned an unexpected media type", failure.message)
        }
    }

    @Test
    fun `DNS wire parsing rejects truncated label bytes and non ASCII code points`() {
        val query = DnsMessage.query(host, 1, 42)
        val truncated = query.copyOf(14).apply { this[2] = 0x81.toByte() }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DnsMessage.addresses(truncated, host, 1, 42)
        }
        assertTrue(failure.message.orEmpty().contains("invalid label"))
        for (label in listOf("a🌐z", "x".repeat(64), "")) {
            assertThrows(IllegalArgumentException::class.java) { DnsMessage.query("$label.example", 1, 42) }
        }
    }
}
