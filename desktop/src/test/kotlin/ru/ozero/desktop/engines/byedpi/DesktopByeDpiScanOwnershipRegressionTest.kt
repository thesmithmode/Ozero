package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class DesktopByeDpiScanOwnershipRegressionTest {
    private val valid = DesktopByeDpiStrategyCandidate("-s1", "-s1")
    private val next = DesktopByeDpiStrategyCandidate("-d1", "-d1")
    private val unsupported = DesktopByeDpiStrategyCandidate("--ip", null)
    private val hosts = listOf("site.example")
    private val address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 10)) as Inet4Address

    @Test
    fun `unsupported catalogue reports every item without DNS or native startup`() {
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { error("unsupported catalogue must not allocate an engine") },
            resolve = { error("unsupported catalogue must not resolve sites") },
            idleNetwork = { true },
        )
        for (timeout in listOf(1, 11, 15)) {
            val results = mutableListOf<DesktopByeDpiStrategyResult>()
            scanner.run(listOf(unsupported), hosts, timeout, results::add)
            assertEquals(listOf(DesktopByeDpiStrategyResult(unsupported)), results)
            assertFalse(scanner.busy)
            assertFalse(scanner.cancel())
            assertTrue(scanner.retryCleanup())
        }
    }

    @Test
    fun `invalid input leaves no ownership and closed scanner refuses subsequent calls`() {
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { error("invalid requests must not allocate") },
            resolve = { error("invalid requests must not resolve") },
            idleNetwork = { true },
        )
        assertThrows(IllegalArgumentException::class.java) { scanner.run(emptyList(), hosts, 1) {} }
        assertThrows(IllegalArgumentException::class.java) { scanner.run(List(129) { valid }, hosts, 1) {} }
        assertThrows(IllegalArgumentException::class.java) { scanner.run(listOf(valid), emptyList(), 1) {} }
        assertThrows(IllegalArgumentException::class.java) {
            scanner.run(listOf(valid), List(65) { "site$it.example" }, 1) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            scanner.run(listOf(valid), listOf("https://site.example"), 1) {}
        }
        for (timeout in listOf(0, 16)) {
            assertThrows(IllegalArgumentException::class.java) { scanner.run(listOf(valid), hosts, timeout) {} }
        }
        assertFalse(scanner.busy)
        assertTrue(scanner.stopAndClose())
        assertThrows(IllegalStateException::class.java) { scanner.run(listOf(valid), hosts, 1) {} }
        assertFalse(scanner.busy)
    }

    @Test
    fun `failed native startup retires runtime before evaluating another candidate`() {
        val events = mutableListOf<String>()
        val failed = runtime(
            start = {
                events += "failed-start"
                throw IOException("controlled native start failure")
            },
            close = { events += "failed-owner-stop" },
        )
        val healthy = runtime(
            start = {
                events += "healthy-start"
                ProxyEngineSession("127.0.0.1", 24001) { events += "healthy-session-stop" }
            },
            close = { events += "healthy-owner-stop" },
        )
        val owners = ArrayDeque(listOf(failed, healthy))
        val results = mutableListOf<DesktopByeDpiStrategyResult>()
        val scanner = scanner { owners.removeFirst() }
        scanner.run(listOf(valid, next), hosts, 1, results::add)
        assertEquals(
            listOf("failed-start", "failed-owner-stop", "healthy-start", "healthy-session-stop", "healthy-owner-stop"),
            events,
        )
        assertEquals(listOf(valid, next), results.map { it.candidate })
        assertTrue(results.first().startFailed)
        assertEquals(1, results.last().successfulSites)
        assertFalse(scanner.busy)
    }

    @Test
    fun `failed initial native cleanup retains exact owner and prevents another allocation`() {
        val failure = IOException("controlled startup failure")
        val cleanupFailure = IOException("controlled stop failure")
        val allocated = AtomicInteger()
        val retired = AtomicInteger()
        var allowStop = false
        val owner = runtime(
            start = { throw failure },
            close = {
                retired.incrementAndGet()
                if (!allowStop) throw cleanupFailure
            },
        )
        val scanner = scanner {
            allocated.incrementAndGet()
            owner
        }
        val error = assertThrows(IllegalStateException::class.java) {
            scanner.run(listOf(valid, next), hosts, 1) { error("failed owner must not publish") }
        }
        assertTrue(error.message.orEmpty().contains("Повторите"))
        assertSame(cleanupFailure, failure.suppressed.single())
        assertTrue(scanner.busy)
        assertEquals(2, retired.get())
        assertThrows(IllegalStateException::class.java) { scanner.run(listOf(valid), hosts, 1) {} }
        assertEquals(1, allocated.get())
        assertFalse(scanner.retryCleanup())
        allowStop = true
        assertTrue(scanner.retryCleanup())
        assertEquals(4, retired.get())
        assertFalse(scanner.busy)
    }

    @Test
    fun `unexpected nonloopback session is closed without testing that endpoint`() {
        val stops = AtomicInteger()
        val ownerStops = AtomicInteger()
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = {
                runtime(
                    start = { ProxyEngineSession("192.0.2.10", 24001) { stops.incrementAndGet() } },
                    close = { ownerStops.incrementAndGet() },
                )
            },
            resolve = { address },
            idleNetwork = { true },
            probe = { _, _, _, _, _, _ -> error("invalid endpoint must not be probed") },
        )
        assertThrows(IllegalStateException::class.java) {
            scanner.run(listOf(valid), hosts, 1) { error("invalid endpoint must not publish") }
        }
        assertEquals(1, stops.get())
        assertEquals(1, ownerStops.get())
        assertFalse(scanner.busy)
    }

    @Test
    fun `cleanup retry cannot close an unfinished scan or permit another scan`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stops = AtomicInteger()
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = {
                runtime(
                    start = { ProxyEngineSession("127.0.0.1", 24001) {} },
                    close = { stops.incrementAndGet() },
                )
            },
            resolve = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                address
            },
            idleNetwork = { true },
            probe = { host, _, _, _, _, _ -> DesktopByeDpiSiteResult(host, 10, status = 200) },
        )
        val task = FutureTask { scanner.run(listOf(valid), hosts, 1) {} }
        val thread = Thread(task)
        thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(scanner.retryCleanup())
            assertThrows(IllegalStateException::class.java) { scanner.run(listOf(valid), hosts, 1) {} }
            assertEquals(0, stops.get())
            release.countDown()
            task.get(5, TimeUnit.SECONDS)
            assertEquals(1, stops.get())
            assertFalse(scanner.busy)
        } finally {
            release.countDown()
            thread.join(5_000)
        }
    }

    private fun scanner(open: () -> DesktopByeDpiScanRuntime) = DesktopByeDpiStrategyScan(
        openRuntime = open,
        resolve = { address },
        idleNetwork = { true },
        probe = { host, _, _, _, _, _ -> DesktopByeDpiSiteResult(host, 10, status = 200) },
    )

    private fun runtime(start: () -> ProxyEngineSession, close: () -> Unit): DesktopByeDpiScanRuntime {
        val engine = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String): ProxyEngineSession = start()
        }
        return DesktopByeDpiScanRuntime(engine, AutoCloseable(close))
    }
}
