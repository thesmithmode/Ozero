package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopVpnApiTest {
    @Test
    fun `tunnel options accept inclusive MTU boundaries and custom packet settings`() {
        val smallest = TunnelOptions(name = "tun0", mtu = TunnelOptions.MIN_MTU)
        val largest = TunnelOptions(
            name = "tun1",
            mtu = TunnelOptions.MAX_MTU,
            addresses = listOf("10.0.0.1/24"),
            routes = listOf("0.0.0.0/0"),
            dnsServers = listOf("1.1.1.1"),
        )

        assertEquals(576, smallest.mtu)
        assertEquals(9000, largest.mtu)
        assertEquals(listOf("10.0.0.1/24"), largest.addresses)
        assertEquals(listOf("0.0.0.0/0"), largest.routes)
        assertEquals(listOf("1.1.1.1"), largest.dnsServers)
    }

    @Test
    fun `tunnel options reject invalid names and MTU values`() {
        assertThrows(IllegalArgumentException::class.java) { TunnelOptions(name = " ") }
        assertThrows(IllegalArgumentException::class.java) { TunnelOptions(name = "\t") }
        assertThrows(IllegalArgumentException::class.java) { TunnelOptions(mtu = TunnelOptions.MIN_MTU - 1) }
        assertThrows(IllegalArgumentException::class.java) { TunnelOptions(mtu = TunnelOptions.MAX_MTU + 1) }
    }

    @Test
    fun `SOCKS credentials enforce byte length and reject control separators`() {
        assertEquals(SocksCredentials("u".repeat(255), "p"), SocksCredentials("u".repeat(255), "p"))
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("", "p") }
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("u", "") }
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("é".repeat(128), "p") }
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("user\nname", "p") }
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("user", "pass\u2028word") }
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("user", "pass\u2029word") }
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("user", "pass\uD800word") }
    }

    @Test
    fun `SOCKS credentials cover byte boundaries and control code point classes`() {
        val acceptedValues = listOf("a".repeat(255), "é".repeat(127) + "a")
        val rejectedValues = listOf("a".repeat(256), "é".repeat(128))
        val controlValues = listOf("\u0000", "\u001f", "\u007f", "\u0085", "\u2028", "\u2029")

        acceptedValues.forEach { value ->
            assertEquals(value, SocksCredentials(value, "p").username)
            assertEquals(value, SocksCredentials("u", value).password)
        }
        rejectedValues.forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { SocksCredentials(value, "p") }
            assertThrows(IllegalArgumentException::class.java) { SocksCredentials("u", value) }
        }
        controlValues.forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { SocksCredentials("u$value", "p") }
            assertThrows(IllegalArgumentException::class.java) { SocksCredentials("u", "p$value") }
        }
    }

    @Test
    fun `SOCKS credentials compare by value and redact secrets from diagnostics`() {
        val first = SocksCredentials("user", "secret")
        val same = SocksCredentials("user", "secret")
        val different = SocksCredentials("user", "other")

        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        assertNotEquals(first, different)
        assertNotEquals(first, SocksCredentials("another", "secret"))
        assertNotEquals(first, "user")
        assertEquals("SocksCredentials(<redacted>)", first.toString())
        assertFalse(first.toString().contains("secret"))
    }

    @Test
    fun `proxy session closes once and remains retryable after close failure`() {
        var closeAttempts = 0
        val closeFailure = IllegalStateException("temporary cleanup failure")
        val session = ProxyEngineSession("127.0.0.1", 1080) {
            closeAttempts++
            if (closeAttempts == 1) throw closeFailure
        }

        assertSame(closeFailure, assertThrows(IllegalStateException::class.java) { session.close() })
        session.close()
        session.close()

        assertEquals(2, closeAttempts)
    }

    @Test
    fun `concurrent proxy close calls release the engine exactly once`() {
        val closeCalls = AtomicInteger()
        val session = ProxyEngineSession("127.0.0.1", 1080) { closeCalls.incrementAndGet() }
        val callers = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val release = CountDownLatch(1)
        try {
            val closeTasks = (0 until 8).map {
                callers.submit {
                    ready.countDown()
                    check(release.await(2, TimeUnit.SECONDS))
                    session.close()
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            release.countDown()
            closeTasks.forEach { it.get(2, TimeUnit.SECONDS) }
            assertEquals(1, closeCalls.get())
        } finally {
            callers.shutdownNow()
        }
    }

    @Test
    fun `proxy session liveness follows normal and exceptional process completion`() {
        val normalExit = CompletableFuture<Int>()
        val failedExit = CompletableFuture<Int>()
        val normal = ProxyEngineSession("127.0.0.1", 1080, normalExit) {}
        val failed = ProxyEngineSession("127.0.0.1", 1081, failedExit) {}

        assertTrue(normal.isAlive())
        assertTrue(failed.isAlive())
        normalExit.complete(0)
        failedExit.completeExceptionally(IllegalStateException("process wait failed"))

        assertFalse(normal.isAlive())
        assertFalse(failed.isAlive())
    }

    @Test
    fun `exit observers see a stopped proxy even before other callbacks run`() {
        val exit = CompletableFuture<Int>()
        val session = ProxyEngineSession("127.0.0.1", 1080, exit) {}
        val observedAlive = session.onExit!!.thenApply { session.isAlive() }

        exit.complete(0)

        assertFalse(observedAlive.toCompletableFuture().join())
        assertTrue(ProxyEngineSession("localhost", 1081) {}.isAlive())
    }

    @Test
    fun `proxy session validates host and port bounds`() {
        assertThrows(IllegalArgumentException::class.java) { ProxyEngineSession("", 1080) {} }
        assertThrows(IllegalArgumentException::class.java) { ProxyEngineSession("127.0.0.1", 0) {} }
        assertThrows(IllegalArgumentException::class.java) { ProxyEngineSession("127.0.0.1", 65_536) {} }
        ProxyEngineSession("127.0.0.1", 65_535) {}
    }
}
