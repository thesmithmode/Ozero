package ru.ozero.desktop.engines.byedpi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

internal class DesktopByeDpiStrategyScanTest {
    private val address = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address
    private val valid = DesktopByeDpiStrategyCandidate("-s1", "-s1")
    private val other = DesktopByeDpiStrategyCandidate("-d1", "-d1")
    private val unsupported = DesktopByeDpiStrategyCandidate("--ip", null)

    @Test
    fun `Android asset commands normalize only known quotes and reject listener and unsupported options`() {
        val source = """
            -n {sni} -Qr -f1
            -l:"\x01\xAB" -a1
            --ip 0.0.0.0
            -n "local.example" -Qr
            -O1
        """.trimIndent()
        val candidates = DesktopByeDpiStrategyCatalog.parseCandidates(source)
        assertEquals("-n google.com -Qr -f1", candidates[0].arguments)
        assertEquals("-l:\\x01\\xAB -a1", candidates[1].arguments)
        candidates.drop(2).forEach { assertNull(it.arguments) }
        val bundled = DesktopByeDpiStrategyCatalog.candidates()
        assertTrue(bundled.size in 60..89)
        assertTrue(bundled.count { it.arguments != null } >= 40)
        assertTrue(bundled.any { it.arguments == null })
        val groups = DesktopByeDpiStrategyCatalog.domainLists()
        assertEquals(10, groups.size)
        assertTrue(groups.first { it.id == "youtube_lite" }.domains.contains("manifest.googlevideo.com"))
        assertTrue(groups.all { it.domains.isNotEmpty() && it.domains.all(ByeDpiDesktopArguments::isDomain) })
    }

    @Test
    fun `multiple Android domain lists are ordered deduplicated and include required media`() {
        val groups = listOf(
            DesktopByeDpiProbeDomainList("a", "A", listOf("youtube.com", "one.example")),
            DesktopByeDpiProbeDomainList("b", "B", listOf("one.example", "two.example")),
        )
        val id = DesktopByeDpiStrategyCatalog.selectionId(setOf("b", "a"), groups)
        assertEquals("a+b", id)
        assertEquals(
            listOf("youtube.com", "one.example", "two.example", "manifest.googlevideo.com"),
            DesktopByeDpiStrategyCatalog.selectedGroup(id, groups)?.domains,
        )
        listOf("", "b+a", "a+a", "a+unknown").forEach {
            assertNull(DesktopByeDpiStrategyCatalog.selectedGroup(it, groups))
        }
        assertNull(
            DesktopByeDpiStrategyCatalog.selectedGroup(
                "a", listOf(DesktopByeDpiProbeDomainList("a", "A", List(65) { "site$it.example" })),
            ),
        )
        val defaults = DesktopByeDpiStrategyCatalog.defaultGroups
        assertEquals(setOf("general", "youtube_lite", "telegram_lite", "instagram_lite", "googlevideo"), defaults)
        assertNotNull(DesktopByeDpiStrategyCatalog.selectedGroup(DesktopByeDpiStrategyCatalog.selectionId(defaults)))
    }

    @Test
    fun `SOCKS handshake uses only exact numeric IPv4 target and rejects failed reply`() {
        val responses = byteArrayOf(5, 0, 5, 0, 0, 1, 127, 0, 0, 1, 0, 0)
        val written = ByteArrayOutputStream()
        val socket = object : Socket() {
            override fun getInputStream() = ByteArrayInputStream(responses)
            override fun getOutputStream() = written
        }
        socket.use { connectNumericSocks(it, address, 443) }
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 5, 1, 0, 1, 1, 2, 3, 4, 1, 187.toByte()),
            written.toByteArray(),
        )
        val denied = object : Socket() {
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf(5, 0, 5, 4, 0, 1))
            override fun getOutputStream() = ByteArrayOutputStream()
        }
        denied.use { assertThrows(IOException::class.java) { connectNumericSocks(it, address, 443) } }
    }

    @Test
    fun `HTTPS measurement verifies status headers and actual positive length body sample`() {
        fun response(value: String) = DataInputStream(value.byteInputStream())
        assertEquals(206, readHttpsResponse(response("HTTP/1.1 206 Partial\r\nContent-Length: 3\r\n\r\nabc")))
        assertEquals(301, readHttpsResponse(response("HTTP/1.1 301 Moved\r\nLocation: /next\r\n\r\n")))
        assertEquals(204, readHttpsResponse(response("HTTP/1.1 204 No Content\r\n\r\n")))
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n"
        assertEquals(200, readHttpsResponse(response(chunked)))
        assertEquals(403, readHttpsResponse(response("HTTP/1.1 403 Forbidden\r\n\r\n")))
        assertThrows(EOFException::class.java) {
            readHttpsResponse(response("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc"))
        }
        for (malformed in listOf(
            "not HTTP\r\n\r\n", "HTTP/1.1 200\r\nContent-Length: -1\r\n\r\n",
            "HTTP/1.1 200\r\nContent-Length: 0\r\nContent-Length: 1\r\n\r\n",
            "HTTP/1.1 200\r\ninvalid header\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 200\r\nTransfer-Encoding: chunked\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 200\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcxx"
        )) {
            assertThrows(IOException::class.java) { readHttpsResponse(response(malformed)) }
        }
    }

    @Test
    fun `HTTPS measurement waits for the final response after bounded informational replies`() {
        fun response(value: String) = DataInputStream(value.byteInputStream())
        val hints = "HTTP/1.1 103 Early Hints\r\nLink: </style.css>; rel=preload\r\n\r\n"
        val success = "HTTP/1.1 206 Partial\r\nContent-Length: 3\r\n\r\nabc"
        assertEquals(206, readHttpsResponse(response(hints + success)))
        assertEquals(206, readHttpsResponse(response("HTTP/1.1 100 Continue\r\n\r\n" + hints + success)))
        assertEquals(206, readHttpsResponse(response(hints.repeat(8) + success)))
        assertEquals(403, readHttpsResponse(response(hints + "HTTP/1.1 403 Forbidden\r\n\r\n")))
        assertThrows(EOFException::class.java) {
            readHttpsResponse(response(hints + "HTTP/1.1 206 Partial\r\nContent-Length: 5\r\n\r\nabc"))
        }
        val oversizedHints = "HTTP/1.1 103 Early Hints\r\nLink: " + "x".repeat(3000) + "\r\n\r\n"
        for (malformed in listOf(
            hints,
            hints.repeat(9) + success,
            oversizedHints.repeat(6) + success,
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n" + success,
            "HTTP/1.1 103 Early Hints\r\nContent-Length: 1\r\n\r\n" + success,
            "HTTP/1.1 103 Early Hints\r\nTransfer-Encoding: chunked\r\n\r\n" + success,
        )) {
            assertThrows(IOException::class.java) { readHttpsResponse(response(malformed)) }
        }
    }

    @Test
    fun `scan uses one owned process at a time keeps individual DNS failures and ranks useful strategies`() {
        val runtime = FakeRuntime()
        val lookups = AtomicInteger()
        val scanner = scanner(runtime, resolve = { host ->
            lookups.incrementAndGet()
            address.takeIf { host != "blocked.example" }
        })
        val results = mutableListOf<DesktopByeDpiStrategyResult>()
        scanner.run(listOf(valid, unsupported, other), listOf("site.example", "blocked.example"), 5, results::add)
        assertEquals(2, runtime.starts)
        assertEquals(2, runtime.sessionCloses)
        assertEquals(1, runtime.runtimeCloses)
        assertEquals(2, lookups.get())
        assertEquals(1, runtime.maxActive)
        assertEquals(3, results.size)
        assertEquals(1, results.first().successfulSites)
        assertEquals(DesktopByeDpiProbeFailure.DNS, results.first().sites.last().failure)
        assertEquals(unsupported, results.sortedWith(desktopByeDpiStrategyRank).last().candidate)
        assertFalse(scanner.busy)
    }

    @Test
    fun `foreign routes or failed DNS cannot produce fake successful strategy results`() {
        val runtime = FakeRuntime()
        var lookups = 0
        var idle = false
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(runtime, runtime) },
            resolve = {
                lookups++
                null
            },
            idleNetwork = { idle },
            cancelPendingNativeStart = {},
        )
        val results = mutableListOf<DesktopByeDpiStrategyResult>()
        val foreign = assertThrows(ByeDpiStrategyScanUnavailable::class.java) {
            scanner.run(listOf(valid), listOf("site.example"), 5, results::add)
        }
        assertEquals(ByeDpiStrategyScanUnavailable.Reason.FOREIGN_OR_UNKNOWN_VPN, foreign.reason)
        assertEquals(0, lookups)
        assertEquals(0, runtime.starts)
        idle = true
        val dns = assertThrows(ByeDpiStrategyScanUnavailable::class.java) {
            scanner.run(listOf(valid), listOf("site.example"), 5, results::add)
        }
        assertEquals(ByeDpiStrategyScanUnavailable.Reason.NO_RESOLVED_SITES, dns.reason)
        assertEquals(1, lookups)
        assertEquals(0, runtime.starts)
        assertTrue(results.isEmpty())
        assertFalse(scanner.busy)
    }

    @Test
    fun `foreign VPN detected after measurement discards result and closes native owner`() {
        val runtime = FakeRuntime()
        val checks = AtomicInteger()
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(runtime, runtime) },
            resolve = { address },
            idleNetwork = { checks.incrementAndGet() <= 2 },
            cancelPendingNativeStart = {},
            probe = { host, _, _, _, _, _ -> DesktopByeDpiSiteResult(host, 12, status = 200) },
        )
        val results = mutableListOf<DesktopByeDpiStrategyResult>()
        val failure = assertThrows(ByeDpiStrategyScanUnavailable::class.java) {
            scanner.run(listOf(valid, other), listOf("site.example"), 5, results::add)
        }
        assertEquals(ByeDpiStrategyScanUnavailable.Reason.FOREIGN_OR_UNKNOWN_VPN, failure.reason)
        assertEquals(1, runtime.starts)
        assertEquals(1, runtime.sessionCloses)
        assertEquals(1, runtime.runtimeCloses)
        assertTrue(results.isEmpty())
        assertFalse(scanner.busy)
    }

    @Test
    fun `cleanup refusal stops scan retains runtime and refuses a second start until exact retry`() {
        val runtime = FakeRuntime().apply {
            failSessionClose = true
            failRuntimeClose = true
        }
        val scanner = scanner(runtime)
        assertThrows(IllegalStateException::class.java) {
            scanner.run(listOf(valid, other), listOf("site.example"), 5) {}
        }
        assertTrue(scanner.busy)
        assertEquals(1, runtime.starts)
        assertThrows(IllegalStateException::class.java) {
            scanner.run(listOf(valid), listOf("site.example"), 5) {}
        }
        assertFalse(scanner.retryCleanup())
        runtime.failRuntimeClose = false
        assertTrue(scanner.retryCleanup())
        assertFalse(scanner.busy)
        assertEquals(1, runtime.starts)
    }

    @Test
    fun `cancel interrupts active probe and closes listener before releasing busy state`() {
        val runtime = FakeRuntime()
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(runtime, runtime) },
            resolve = { address },
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { host, _, _, _, _, _ ->
                entered.countDown()
                try {
                    CountDownLatch(1).await()
                    error("The active probe was not interrupted")
                } finally {
                    released.countDown()
                }
            },
        )
        val worker = Thread {
            runCatching { scanner.run(listOf(valid, other), listOf("site.example"), 5) {} }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            scanner.cancel()
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertTrue(scanner.stopAndClose())
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertFalse(scanner.busy)
            assertEquals(1, runtime.starts)
            assertEquals(0, runtime.active)
        } finally {
            scanner.cancel()
            worker.join(5_000)
        }
    }

    @Test
    fun `cancel during native startup requests exact stop and cannot advance to new candidate`() {
        val entered = CountDownLatch(1)
        val cancelNative = CountDownLatch(1)
        val disposed = AtomicInteger()
        val started = AtomicInteger()
        val runtime = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String): ProxyEngineSession {
                started.incrementAndGet()
                entered.countDown()
                CountDownLatch(1).await()
                error("Native start was not interrupted")
            }
        }
        val scanner = DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(runtime, AutoCloseable { disposed.incrementAndGet() }) },
            resolve = { address },
            idleNetwork = { true },
            cancelPendingNativeStart = { cancelNative.countDown() },
        )
        val worker = Thread {
            runCatching { scanner.run(listOf(valid, other), listOf("site.example"), 5) {} }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            scanner.cancel()
            assertTrue(cancelNative.await(5, TimeUnit.SECONDS))
            assertTrue(scanner.stopAndClose())
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertEquals(1, started.get())
            assertEquals(1, disposed.get())
            assertFalse(scanner.busy)
        } finally {
            scanner.cancel()
            worker.join(5_000)
        }
    }

    @Test
    fun `stop during candidate close is idempotent and never interrupts owned cleanup`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtime = FakeRuntime().apply {
            beforeSessionClose = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val scanner = scanner(runtime)
        val results = mutableListOf<DesktopByeDpiStrategyResult>()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            runCatching {
                scanner.run(listOf(valid, other), listOf("site.example"), 5, results::add)
            }.onFailure(failure::set)
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(scanner.cancel())
            assertTrue(scanner.cancel())
            assertTrue(scanner.busy)
            assertEquals(0, runtime.sessionCloses)
            release.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertNull(failure.get())
            assertFalse(scanner.busy)
            assertEquals(1, runtime.starts)
            assertEquals(1, runtime.sessionCloses)
            assertEquals(1, runtime.runtimeCloses)
            assertTrue(results.isEmpty())
        } finally {
            release.countDown()
            scanner.cancel()
            worker.join(5_000)
        }
    }

    private fun scanner(runtime: FakeRuntime, resolve: (String) -> Inet4Address? = { address }) =
        DesktopByeDpiStrategyScan(
            openRuntime = { DesktopByeDpiScanRuntime(runtime, runtime) },
            resolve = resolve,
            idleNetwork = { true },
            cancelPendingNativeStart = {},
            probe = { host, ip, _, _, _, _ ->
                if (ip == null) {
                    DesktopByeDpiSiteResult(host, 0, failure = DesktopByeDpiProbeFailure.DNS)
                } else {
                    DesktopByeDpiSiteResult(host, 12, status = 200)
                }
            },
        )

    private class FakeRuntime : DesktopProxyEngine, AutoCloseable {
        override val id = "byedpi"
        var starts = 0
        var active = 0
        var maxActive = 0
        var sessionCloses = 0
        var runtimeCloses = 0
        var failSessionClose = false
        var failRuntimeClose = false
        var beforeSessionClose: () -> Unit = {}
        override fun start(configJson: String): ProxyEngineSession {
            val args = org.json.JSONObject(configJson)
            assertNotNull(args.optString("args"))
            assertEquals("DISABLED", args.getString("hostsMode"))
            starts++
            active++
            maxActive = maxOf(maxActive, active)
            return ProxyEngineSession("127.0.0.1", 24_000) {
                beforeSessionClose()
                if (failSessionClose) error("session refused stop")
                sessionCloses++
                active--
            }
        }

        override fun close() {
            runtimeCloses++
            if (failRuntimeClose) error("runtime refused stop")
            active = 0
        }
    }
}
