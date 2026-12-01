package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpstreamBypassResolverTest {
    @Test
    fun `resolves normalized hostnames into exact ipv4 and ipv6 bypass routes`() {
        val lookedUp = mutableListOf<String>()
        val resolver = UpstreamBypassResolver { hostname ->
            lookedUp += hostname
            arrayOf(
                InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 19)),
                InetAddress.getByAddress(byteArrayOf(
                    0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 19,
                )),
            )
        }

        val routes = resolver.resolve(listOf("Proxy.Example."))

        assertEquals(listOf("proxy.example."), lookedUp)
        assertEquals(listOf("192.0.2.19/32", "2001:db8::13/128"), routes)
    }

    @Test
    fun `numeric upstream addresses do not invoke hostname lookup`() {
        val resolver = UpstreamBypassResolver {
            throw AssertionError("Numeric upstream addresses must not use DNS")
        }

        val routes = resolver.resolve(listOf("192.0.2.19", "2001:db8::13"))

        assertEquals(listOf("192.0.2.19/32", "2001:db8::13/128"), routes)
    }

    @Test
    fun `failed secure resolution does not fall back to another resolver`() {
        val resolver = UpstreamBypassResolver { throw IllegalStateException("DoH unavailable") }

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("proxy.example"))
        }
    }

    @Test
    fun `resolves required and optional hosts concurrently and skips failed optional host`() {
        val started = CountDownLatch(3)
        val release = CountDownLatch(1)
        val resolver = UpstreamBypassResolver { hostname ->
            started.countDown()
            assertTrue(release.await(2, TimeUnit.SECONDS))
            if (hostname == "optional.example") throw IllegalStateException("Optional endpoint unavailable")
            arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 77)))
        }
        val result = java.util.concurrent.CompletableFuture.supplyAsync {
            resolver.resolve(listOf("required-a.example", "required-b.example"), listOf("optional.example"))
        }

        assertTrue(started.await(1, TimeUnit.SECONDS), "All endpoint lookups should start in parallel")
        release.countDown()
        assertEquals(listOf("192.0.2.77/32"), result.get(2, TimeUnit.SECONDS))
    }

    @Test
    fun `required hosts fail closed at the total deadline and cancel pending work`() {
        val entered = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val resolver = UpstreamBypassResolver(
            lookup = {
                entered.countDown()
                CountDownLatch(1).await()
                arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 78)))
            },
            totalTimeoutMillis = 100,
            cancelPending = { cancelled.set(true) },
        )

        val result = java.util.concurrent.CompletableFuture.runAsync {
            assertThrows(RouteConfigurationException::class.java) {
                resolver.resolve(listOf("required.example"))
            }
        }
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        result.get(2, TimeUnit.SECONDS)
        assertTrue(cancelled.get(), "Outstanding endpoint lookups should be cancelled")
    }

    @Test
    fun `optional host timeout does not discard resolved required routes`() {
        val resolver = UpstreamBypassResolver(
            lookup = { hostname ->
                if (hostname == "optional.example") {
                    CountDownLatch(1).await()
                }
                arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 79)))
            },
            totalTimeoutMillis = 100,
        )

        assertEquals(
            listOf("192.0.2.79/32"),
            resolver.resolve(listOf("required.example"), listOf("optional.example")),
        )
    }
}
