package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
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
    private const val RANK_TIMEOUT_MS = 5_000L

    fun filter(nodes: List<GfVpnNode>, selection: String): List<GfVpnNode> = when {
        selection.isBlank() || selection == AUTO -> nodes
        selection.startsWith(COUNTRY_PREFIX) -> {
            val code = GfVpnCountries.normalize(selection.removePrefix(COUNTRY_PREFIX))
            nodes.filter { code != null && it.country == code }
        }
        else -> {
            val selectedKey = canonicalSelection(nodes, selection)
            nodes.filter { it.key == selectedKey }
        }
    }

    /** An old endpoint key previously selected the first WireGuard variant in catalogue order. */
    internal fun canonicalSelection(nodes: List<GfVpnNode>, selection: String): String {
        if (selection.isBlank() || selection == AUTO || selection.startsWith(COUNTRY_PREFIX)) return selection
        return nodes.firstOrNull { it.key == selection }?.key
            ?: nodes.firstOrNull { it.protocol == GfVpnProtocol.WIREGUARD && it.legacyKey == selection }?.key
            ?: selection
    }

    /** Ranks candidates by measured latency; unreachable nodes are dropped. Probes run in parallel. */
    fun rank(nodes: List<GfVpnNode>, probe: GfVpnLatencyProbe): List<Pair<GfVpnNode, Long>> =
        rankWithin(nodes, probe, RANK_TIMEOUT_MS)

    internal fun rankWithin(
        nodes: List<GfVpnNode>,
        probe: GfVpnLatencyProbe,
        timeoutMillis: Long,
    ): List<Pair<GfVpnNode, Long>> {
        if (nodes.isEmpty()) return emptyList()
        require(timeoutMillis > 0)
        val pool = Executors.newFixedThreadPool(nodes.size.coerceAtMost(MAX_PARALLEL)) { runnable ->
            Thread(runnable, "ozero-gfvpn-urltest").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<Pair<Int, Long?>>(pool)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val futures = nodes.mapIndexed { index, node -> completion.submit(Callable { index to probe.latencyMs(node) }) }
        try {
            val results = mutableListOf<Pair<Int, Long>>()
            repeat(nodes.size) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return@repeat
                val finished = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: return@repeat
                try {
                    val (index, latency) = finished.get()
                    if (latency != null) results += index to latency
                } catch (_: ExecutionException) {
                    // A failed probe must not discard other reachable nodes.
                }
            }
            return results.sortedWith(compareBy<Pair<Int, Long>> { it.second }.thenBy { it.first })
                .map { (index, latency) -> nodes[index] to latency }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Проверка серверов gfVPN прервана", failure)
        } finally {
            futures.forEach { it.cancel(true) }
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
