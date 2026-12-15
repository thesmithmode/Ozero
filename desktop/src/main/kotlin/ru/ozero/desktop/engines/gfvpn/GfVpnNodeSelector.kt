package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Measures reachability of one node in milliseconds, or null when it cannot be reached. */
fun interface GfVpnLatencyProbe {
    fun latencyMs(node: GfVpnNode): Long?
}

/**
 * TCP connect latency for stream transports (VLESS/VMess/Trojan). hysteria2 and WireGuard run over
 * UDP and cannot be measured by a TCP handshake; they report [UDP_UNMEASURED] so they stay selectable
 * but rank after nodes with a measured latency.
 */
class GfVpnTcpLatencyProbe(private val timeoutMs: Int = DEFAULT_TIMEOUT_MS) : GfVpnLatencyProbe {
    override fun latencyMs(node: GfVpnNode): Long? {
        if (node.protocol.runtime != GfVpnRuntimeKind.XRAY) return UDP_UNMEASURED
        val started = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(node.host, node.port), timeoutMs) }
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Int = 3_000
        const val UDP_UNMEASURED: Long = 9_999
    }
}

/** Selection "auto" picks the fastest reachable node; "country:XX" restricts to a country; otherwise a node key. */
object GfVpnNodeSelector {
    const val AUTO: String = "auto"
    private const val COUNTRY_PREFIX = "country:"
    private const val MAX_PARALLEL = 16

    fun filter(nodes: List<GfVpnNode>, selection: String): List<GfVpnNode> = when {
        selection.isBlank() || selection == AUTO -> nodes
        selection.startsWith(COUNTRY_PREFIX) -> {
            val code = GfVpnCountries.normalize(selection.removePrefix(COUNTRY_PREFIX))
            nodes.filter { code != null && it.country == code }
        }
        else -> nodes.filter { it.key == selection }
    }

    /** Ranks candidates by measured latency; unreachable nodes are dropped. Probes run in parallel. */
    fun rank(nodes: List<GfVpnNode>, probe: GfVpnLatencyProbe): List<Pair<GfVpnNode, Long>> {
        if (nodes.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(nodes.size.coerceAtMost(MAX_PARALLEL)) { runnable ->
            Thread(runnable, "ozero-gfvpn-urltest").apply { isDaemon = true }
        }
        try {
            val futures = nodes.map { node -> pool.submit(Callable { node to probe.latencyMs(node) }) }
            return futures.mapNotNull { future ->
                val (node, latency) = future.get()
                latency?.let { node to it }
            }.sortedBy { it.second }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Candidates in start order: the filtered selection ranked fastest-first. */
    fun candidates(nodes: List<GfVpnNode>, selection: String, probe: GfVpnLatencyProbe): List<GfVpnNode> {
        val filtered = filter(nodes, selection)
        if (filtered.size == 1) return filtered
        return rank(filtered, probe).map { it.first }
    }
}
