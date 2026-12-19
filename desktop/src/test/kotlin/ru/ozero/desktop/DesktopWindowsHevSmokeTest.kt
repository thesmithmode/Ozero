package ru.ozero.desktop

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle

class DesktopWindowsHevSmokeTest {
    private enum class Fault { NONE, CONFLICT, EXIT, MISSING, MARKER, DNS, HANG, LEAK }

    private class Probe(private val fault: Fault) {
        val stages = ConcurrentLinkedQueue<String>()
        val leases = mutableSetOf<java.util.UUID>()
        var closes = 0
        private var proxyPort = 0

        private fun socket(host: String, port: Int): Socket {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", proxyPort))
            return Socket(proxy).apply {
                soTimeout = 3000
                connect(InetSocketAddress(host, port), 3000)
            }
        }

        private fun snapshot(prefixes: Set<String>): List<String> {
            assertEquals(setOf("203.0.113.7/32", "198.51.100.2/32"), prefixes)
            if (fault == Fault.CONFLICT || (fault == Fault.LEAK && closes > 0)) return listOf("occupied")
            if (closes == leases.size) return emptyList()
            if (fault == Fault.MISSING) return listOf("203.0.113.7/32|tun")
            return prefixes.map { "$it|interface" }
        }

        private fun lease() = object : HevProcessHandle {
            override val onExit = CompletableFuture<Int>()
            override fun isAlive() = !onExit.isDone
            override fun awaitExit(timeoutMillis: Long) = fault == Fault.EXIT || (!isAlive() && fault != Fault.HANG)
            override fun exitCodeOrNull() = onExit.getNow(null)
            override fun close() {
                closes++
                onExit.complete(0)
            }
        }

        fun run() = DesktopWindowsPackageSmoke.verifyInstalledHevTraffic(
            reportStage = { stages.add(it) },
            snapshot = ::snapshot,
            start = {
                assertTrue(leases.add(it.leaseId))
                assertEquals("127.0.0.1", it.proxyHost)
                proxyPort = it.proxyPort
                lease()
            },
            http = { host, port, connected, report ->
                socket(host, port).use { client ->
                    connected()
                    val request = "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().write(request.toByteArray())
                    val marker = readInstalledHttpMarker(client.getInputStream(), report)
                    if (fault == Fault.MARKER) "wrong" else marker
                }
            },
            dns = { host ->
                check(fault != Fault.DNS) { "DNS failed" }
                socket(host, InstalledDnsProbe.PORT).use { client ->
                    client.getOutputStream().write(InstalledDnsProbe.query)
                    val expected = InstalledDnsProbe.response
                    assertArrayEquals(expected, client.getInputStream().readNBytes(expected.size))
                }
            },
        )
    }

    @Test
    fun `two local SOCKS cycles deliver HTTP and DNS and release independent HEV leases`() {
        val probe = Probe(Fault.NONE)
        probe.run()
        assertEquals(2, probe.leases.size)
        assertEquals(2, probe.closes)
        assertEquals(2, probe.stages.count { it == "package:hev-route-restored" })
        assertTrue("package:hev-reconnect-verified" in probe.stages)
    }

    @Test
    fun `probe rejects broken traffic and lease state without reconnecting`() {
        val cases = mapOf(
            Fault.CONFLICT to "already exists",
            Fault.EXIT to "exited during startup",
            Fault.MISSING to "did not install",
            Fault.MARKER to "HTTP marker",
            Fault.DNS to "DNS failed",
            Fault.HANG to "did not stop",
            Fault.LEAK to "did not restore",
        )
        for ((fault, reason) in cases) {
            val probe = Probe(fault)
            val failure = assertThrows(IllegalStateException::class.java) { probe.run() }
            assertTrue(failure.message.orEmpty().contains(reason), failure.message)
            assertEquals(if (fault == Fault.CONFLICT) 0 else 1, probe.closes)
            assertEquals(probe.leases.size, probe.closes)
            assertTrue("package:hev-reconnect" !in probe.stages)
        }
    }
}
