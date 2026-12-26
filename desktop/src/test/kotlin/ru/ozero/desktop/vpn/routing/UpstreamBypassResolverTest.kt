package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpstreamBypassResolverTest {
    @Test
    fun `exhausted resolver rejects required lookups and skips optional ones`() {
        val executor = Executors.newSingleThreadExecutor().apply { shutdown() }
        val resolver = UpstreamBypassResolver(
            scopedLookup = { _, _ -> error("Unexpected DNS lookup") },
            executor = executor,
        )
        val failure = assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("192.0.2.1", "required.example"))
        }
        assertEquals("Secure upstream DNS is at capacity", failure.message)
        assertEquals(
            listOf("192.0.2.1/32"),
            resolver.resolve(listOf("192.0.2.1"), listOf("optional.example")),
        )
    }

    @Test
    fun `disabled IPv6 selects the IPv4 only upstream lookup`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 19))
        val usedNormal = AtomicBoolean(false)
        val usedIpv4 = AtomicBoolean(false)
        val resolver = UpstreamBypassResolver(
            scopedLookup = { _, _ ->
                usedNormal.set(true)
                arrayOf(ipv4, ipv6Address())
            },
            ipv4Lookup = { _, _ ->
                usedIpv4.set(true)
                arrayOf(ipv4)
            },
        )

        assertEquals(listOf("192.0.2.19/32"), resolver.resolve(listOf("proxy.example"), ipv6Enabled = false))
        assertTrue(usedIpv4.get())
        assertFalse(usedNormal.get())

        resolver.resolve(listOf("proxy.example"), ipv6Enabled = true)
        assertTrue(usedNormal.get())
    }

    @Test
    fun `disabled IPv6 removes AAAA bypasses while keeping required IPv4 endpoints`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 19))
        val ipv6 = ipv6Address()
        val resolver = UpstreamBypassResolver(lookup = { arrayOf(ipv4, ipv6) })

        assertEquals(listOf("192.0.2.19/32"), resolver.resolve(listOf("proxy.example"), ipv6Enabled = false))
        assertEquals(
            listOf("192.0.2.19/32", "2001:db8::13/128"),
            resolver.resolve(listOf("proxy.example"), ipv6Enabled = true),
        )
    }

    @Test
    fun `required IPv6 only endpoints fail when IPv6 is disabled`() {
        val ipv6 = ipv6Address()
        val resolver = UpstreamBypassResolver(lookup = { arrayOf(ipv6) })

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("192.0.2.19", "proxy.example"), ipv6Enabled = false)
        }
        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("2001:db8::13"), ipv6Enabled = false)
        }
    }

    @Test
    fun `resolves normalized hostnames into exact ipv4 and ipv6 bypass routes`() {
        val lookedUp = mutableListOf<String>()
        val resolver = UpstreamBypassResolver(lookup = { hostname ->
            lookedUp += hostname
            arrayOf(
                InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 19)),
                InetAddress.getByAddress(
                    byteArrayOf(
                        0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                        0, 0, 0, 0, 0, 0, 0, 19,
                    ),
                ),
            )
        })

        val routes = resolver.resolve(listOf("Proxy.Example."))

        assertEquals(listOf("proxy.example."), lookedUp)
        assertEquals(listOf("192.0.2.19/32", "2001:db8::13/128"), routes)
    }

    @Test
    fun `numeric upstream addresses do not invoke hostname lookup`() {
        val resolver = UpstreamBypassResolver(lookup = {
            throw AssertionError("Numeric upstream addresses must not use DNS")
        })

        val routes = resolver.resolve(listOf("192.0.2.19", "2001:db8::13"))

        assertEquals(listOf("192.0.2.19/32", "2001:db8::13/128"), routes)
    }

    @Test
    fun `malformed optional numeric addresses are skipped without hostname lookup`() {
        var lookupCount = 0
        val resolver = UpstreamBypassResolver(lookup = {
            lookupCount++
            arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 20)))
        })

        val routes = resolver.resolve(listOf("192.0.2.19"), listOf("192.0.2.999"))

        assertEquals(listOf("192.0.2.19/32"), routes)
        assertEquals(0, lookupCount)
    }

    @Test
    fun `failed secure resolution does not fall back to another resolver`() {
        val resolver = UpstreamBypassResolver(lookup = { throw IllegalStateException("DoH unavailable") })

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("proxy.example"))
        }
    }

    @Test
    fun `resolves required and optional hosts concurrently and skips failed optional host`() {
        val started = CountDownLatch(3)
        val release = CountDownLatch(1)
        val resolver = UpstreamBypassResolver(lookup = { hostname ->
            started.countDown()
            assertTrue(release.await(2, TimeUnit.SECONDS))
            if (hostname == "optional.example") throw IllegalStateException("Optional endpoint unavailable")
            arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 77)))
        })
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

    @Test
    fun `cancelling one concurrent batch leaves sibling batch DoH calls active`() {
        val slowStarted = CountDownLatch(1)
        val siblingStarted = CountDownLatch(1)
        val siblingRelease = CountDownLatch(1)
        val slowCancelled = AtomicBoolean(false)
        val siblingCancelled = AtomicBoolean(false)
        val resolver = UpstreamBypassResolver(
            scopedLookup = { hostname, cancellation ->
                val flag = if (hostname == "slow.example") slowCancelled else siblingCancelled
                cancellation.register { flag.set(true) }
                if (hostname == "slow.example") {
                    slowStarted.countDown()
                    CountDownLatch(1).await()
                } else {
                    siblingStarted.countDown()
                    assertTrue(siblingRelease.await(5, TimeUnit.SECONDS))
                }
                arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 88)))
            },
            totalTimeoutMillis = 10_000,
        )
        val slowBatch = java.util.concurrent.CompletableFuture.runAsync {
            assertThrows(RouteConfigurationException::class.java) {
                resolver.resolveWithTimeout(listOf("slow.example"), 250)
            }
        }

        assertTrue(slowStarted.await(1, TimeUnit.SECONDS))
        val siblingBatch = java.util.concurrent.CompletableFuture.supplyAsync {
            resolver.resolve(listOf("sibling.example"))
        }
        assertTrue(siblingStarted.await(1, TimeUnit.SECONDS))
        slowBatch.get(3, TimeUnit.SECONDS)
        assertTrue(slowCancelled.get())
        assertFalse(siblingCancelled.get(), "An active sibling batch must not be cancelled")
        assertFalse(siblingBatch.isDone, "Sibling batch remains active until explicitly released")
        siblingRelease.countDown()
        assertEquals(listOf("192.0.2.88/32"), siblingBatch.get(2, TimeUnit.SECONDS))
        assertFalse(siblingCancelled.get(), "Completed sibling batch must remain unaffected")
    }

    @Test
    fun `optional numeric endpoint is skipped atomically at route limit`() {
        val fullTable = Array(256) { index -> testAddress(index) }
        val resolver = UpstreamBypassResolver(lookup = { arrayOf(*fullTable) })

        val routes = resolver.resolve(listOf("required.example"), listOf("192.0.2.200"))

        assertEquals(256, routes.size)
        assertEquals(false, routes.contains("192.0.2.200/32"))
    }

    @Test
    fun `optional DNS endpoint is skipped without partial routes at route limit`() {
        val requiredRoutes = Array(255) { index -> testAddress(index) }
        val resolver = UpstreamBypassResolver(lookup = { hostname ->
            if (hostname == "optional.example") {
                arrayOf(testAddress(300), testAddress(301))
            } else {
                requiredRoutes
            }
        })

        val routes = resolver.resolve(listOf("required.example"), listOf("optional.example"))

        assertEquals(255, routes.size)
        assertEquals(false, routes.contains("10.0.1.44/32"))
        assertEquals(false, routes.contains("10.0.1.45/32"))
    }

    @Test
    fun `host mapping excludes an optional answer rejected by the route limit`() {
        val requiredRoutes = Array(255) { index -> testAddress(index) }
        val resolver = UpstreamBypassResolver(lookup = { hostname ->
            if (hostname == "optional.example") arrayOf(testAddress(300), testAddress(301)) else requiredRoutes
        })
        val admitted = resolver.resolveHostRoutes(listOf("required.example"), listOf("optional.example"), true)
        assertEquals(255, admitted.getValue("required.example").size)
        assertFalse("optional.example" in admitted)
        assertTrue(admitted.values.flatten().none { it == "10.0.1.44/32" || it == "10.0.1.45/32" })
    }

    @Test
    fun `host mapping runs required lookups together and cancels slow optional lookup at deadline`() {
        val requiredStarted = CountDownLatch(2)
        val optionalStarted = CountDownLatch(1)
        val optionalCancelled = AtomicBoolean(false)
        val workers = Executors.newFixedThreadPool(3)
        val resolver = UpstreamBypassResolver(
            scopedLookup = { hostname, cancellation ->
                if (hostname == "optional.example") {
                    cancellation.register { optionalCancelled.set(true) }
                    optionalStarted.countDown()
                    CountDownLatch(1).await()
                }
                requiredStarted.countDown()
                check(requiredStarted.await(2, TimeUnit.SECONDS))
                arrayOf(testAddress(if (hostname == "first.example") 1 else 2))
            },
            totalTimeoutMillis = 1_000,
            executor = workers,
        )
        try {
            val admitted = resolver.resolveHostRoutes(
                listOf("first.example", "second.example"), listOf("optional.example"), false,
            )
            assertTrue(optionalStarted.await(1, TimeUnit.SECONDS))
            assertTrue(optionalCancelled.get())
            assertEquals(listOf("10.0.0.1/32"), admitted["first.example"])
            assertEquals(listOf("10.0.0.2/32"), admitted["second.example"])
            assertFalse("optional.example" in admitted)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `required routes fail closed when they exceed route limit`() {
        val tooManyRoutes = Array(257) { index -> testAddress(index) }
        val resolver = UpstreamBypassResolver(lookup = { arrayOf(*tooManyRoutes) })

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("required.example"))
        }
    }

    private fun ipv6Address(): InetAddress = InetAddress.getByAddress(
        byteArrayOf(
            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 19,
        ),
    )

    private fun testAddress(index: Int): InetAddress = InetAddress.getByAddress(
        byteArrayOf(
            10,
            (index ushr 16).toByte(),
            (index ushr 8).toByte(),
            index.toByte(),
        ),
    )
}
