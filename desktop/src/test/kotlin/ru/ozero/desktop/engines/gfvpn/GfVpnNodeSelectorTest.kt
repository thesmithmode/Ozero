package ru.ozero.desktop.engines.gfvpn

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnNodeSelectorTest {
    private val de = GfVpnNode(GfVpnProtocol.TROJAN, "🇩🇪 Berlin", "de.example", 443, "pw")
    private val nl = GfVpnNode(GfVpnProtocol.TROJAN, "NL Amsterdam", "nl.example", 443, "pw")
    private val fi = GfVpnNode(GfVpnProtocol.HYSTERIA2, "x", "fi.example", 443, "pw", countryCode = "FI")

    @Test
    fun filtersByAutoCountryAndKey() {
        val all = listOf(de, nl, fi)
        assertEquals(all, GfVpnNodeSelector.filter(all, "auto"))
        assertEquals(all, GfVpnNodeSelector.filter(all, ""))
        assertEquals(listOf(fi), GfVpnNodeSelector.filter(all, "country:fi"))
        assertEquals(emptyList<GfVpnNode>(), GfVpnNodeSelector.filter(all, "country:???"))
        assertEquals(listOf(nl), GfVpnNodeSelector.filter(all, nl.key))
    }

    @Test
    fun ranksFastestFirstAndDropsUnreachable() {
        val latencies = mapOf(de to 80L, nl to 20L, fi to null)
        val ranked = GfVpnNodeSelector.rank(listOf(de, nl, fi)) { latencies[it] }
        assertEquals(listOf(nl to 20L, de to 80L), ranked)
        assertEquals(emptyList<Pair<GfVpnNode, Long>>(), GfVpnNodeSelector.rank(emptyList()) { 1L })
        assertEquals(listOf(nl, de), GfVpnNodeSelector.candidates(listOf(de, nl, fi), "auto") { latencies[it] })
        // A single explicit choice is started without probing, so UDP or slow nodes stay usable.
        assertEquals(listOf(fi), GfVpnNodeSelector.candidates(listOf(de, nl, fi), fi.key) { null })
    }

    @Test
    fun keepsCompletedProbesWhenAnotherFailsOrTimesOut() {
        val blocked = CountDownLatch(1)
        val probe = GfVpnLatencyProbe { node ->
            when (node) {
                de -> 15L
                nl -> throw IllegalStateException("probe failed")
                else -> {
                    blocked.await()
                    null
                }
            }
        }
        try {
            assertEquals(listOf(de to 15L), GfVpnNodeSelector.rankWithin(listOf(de, nl, fi), probe, 1_000))
        } finally {
            blocked.countDown()
        }
    }

    @Test
    fun tcpProbeMeasuresRealConnectsAndMarksUdpNodes() {
        val probe = GfVpnTcpLatencyProbe(timeoutMs = 500)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val node = de.copy(host = "127.0.0.1", port = server.localPort)
            assertNotNull(probe.latencyMs(node))
        }
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertNull(probe.latencyMs(de.copy(host = "127.0.0.1", port = closedPort)))
        assertNull(probe.latencyMs(de.copy(host = "192.0.2.1")))
        assertEquals(GfVpnTcpLatencyProbe.UDP_UNMEASURED, probe.latencyMs(fi))
        assertTrue(GfVpnTcpLatencyProbe.DEFAULT_TIMEOUT_MS > 0)
    }
}
