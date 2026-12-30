package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray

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
            // Socket.connect on a platform thread is interruptible when backed by a channel.
            // A cancelled ranking round must release the direct socket before the TUN takes over.
            SocketChannel.open().use { it.socket().connect(InetSocketAddress(node.host, node.port), timeoutMs) }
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
    const val PERFORMANCE = "performance"
    const val RELIABILITY = "reliability"
    const val WHITELIST = "whitelist-ru"
    private const val FAST_RANK_TIMEOUT_MS = 1_500L
    private const val COUNTRY_PREFIX = "country:"
    private const val MAX_PARALLEL = 16
    private const val RANK_TIMEOUT_MS = 5_000L

    internal fun isGroup(selection: String): Boolean =
        selection.isBlank() || selection in GfVpnDesktopOptions.SERVER_MODES || selection.startsWith(COUNTRY_PREFIX)

    /** The whitelist is resolved from the subscription provenance before reaching the runtime. */
    internal fun runtimeSelection(selection: String) = if (selection == WHITELIST) RELIABILITY else selection

    fun filter(nodes: List<GfVpnNode>, selection: String): List<GfVpnNode> = when {
        selection.isBlank() || selection in setOf(AUTO, PERFORMANCE, RELIABILITY) -> nodes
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
        if (isGroup(selection)) return selection
        if (isAmbiguousLegacySelection(nodes, selection)) return "$selection\u0000"
        return nodes.firstOrNull { it.key == selection }?.key
            ?: nodes.firstOrNull { it.protocol == GfVpnProtocol.WIREGUARD && it.legacyKey == selection }?.key
            ?: nodes.filter {
                it.network == "xhttp" &&
                    it.xhttpSettings != null &&
                    selection.startsWith(it.key.substringBeforeLast(":xh:") + "#") &&
                    selection.endsWith(":xh:" + it.key.substringAfterLast(":xh:"))
            }.singleOrNull()?.key
            ?: nodes.filter { it.network == "xhttp" && it.legacyKey == selection }.singleOrNull()?.key
            ?: selection
    }

    internal fun isAmbiguousLegacySelection(nodes: List<GfVpnNode>, selection: String): Boolean {
        val matches = nodes.filter { it.legacyKey == selection }
        return matches.size > 1 && matches.any { it.network == "xhttp" }
    }

    /** Ranks measured candidates by latency. Missing results remain unmeasured, not unreachable. */
    fun rank(nodes: List<GfVpnNode>, probe: GfVpnLatencyProbe): List<Pair<GfVpnNode, Long>> =
        rankWithin(nodes, probe, RANK_TIMEOUT_MS)

    internal fun rankWithin(
        nodes: List<GfVpnNode>,
        probe: GfVpnLatencyProbe,
        timeoutMillis: Long,
    ): List<Pair<GfVpnNode, Long>> = rankSnapshot(nodes, probe, timeoutMillis).reachable

    internal fun measureCompleted(nodes: List<GfVpnNode>, probe: GfVpnLatencyProbe): Map<GfVpnNode, Long?> =
        rankSnapshot(nodes, probe, RANK_TIMEOUT_MS).completed

    private data class RankSnapshot(
        val reachable: List<Pair<GfVpnNode, Long>>,
        val completed: Map<GfVpnNode, Long?>,
        val unknown: List<GfVpnNode>,
    )

    private fun rankSnapshot(
        nodes: List<GfVpnNode>,
        probe: GfVpnLatencyProbe,
        timeoutMillis: Long,
    ): RankSnapshot {
        if (nodes.isEmpty()) return RankSnapshot(emptyList(), emptyMap(), emptyList())
        require(timeoutMillis > 0)
        val started = AtomicIntegerArray(nodes.size)
        val pool = Executors.newFixedThreadPool(nodes.size.coerceAtMost(MAX_PARALLEL)) { runnable ->
            Thread(runnable, "ozero-gfvpn-urltest").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<Pair<Int, Long?>>(pool)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val futures = nodes.mapIndexed { index, node ->
            completion.submit(
                Callable {
                    started.set(index, 1)
                    index to probe.latencyMs(node)
                }
            )
        }
        try {
            val completed = linkedMapOf<Int, Long?>()
            repeat(nodes.size) {
                val remaining = deadline - System.nanoTime()
                val finished = if (remaining >
                    0
                ) {
                    completion.poll(remaining, TimeUnit.NANOSECONDS)
                } else {
                    completion.poll()
                }
                if (finished == null) return@repeat
                try {
                    val (index, latency) = finished.get()
                    completed[index] = latency
                } catch (_: ExecutionException) {
                    // An exception does not establish that the endpoint is unreachable.
                }
            }
            val reachable = completed.mapNotNull { (index, latency) -> latency?.let { index to it } }
                .sortedWith(compareBy<Pair<Int, Long>> { it.second }.thenBy { it.first })
                .map { (index, latency) -> nodes[index] to latency }
            // Prefer work the bounded rank queue never reached over timed-out probes.
            // Even after the deadline such nodes remain candidates for the bounded runtime attempts.
            val unknown = nodes.indices.filterNot(completed::containsKey)
                .sortedBy(started::get).map(nodes::get)
            return RankSnapshot(reachable, completed.mapKeys { (index, _) -> nodes[index] }, unknown)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Проверка серверов gfVPN прервана", failure)
        } finally {
            pool.shutdownNow()
            futures.forEach { it.cancel(true) }
        }
    }

    /** Measured reachable candidates first, followed by nodes the bounded probe could not finish. */
    fun candidates(nodes: List<GfVpnNode>, selection: String, probe: GfVpnLatencyProbe): List<GfVpnNode> =
        candidatesWithin(
            nodes, selection, probe,
            rankingTimeoutMs(selection),
        )

    internal fun rankingTimeoutMs(selection: String): Long =
        if (selection == PERFORMANCE) FAST_RANK_TIMEOUT_MS else RANK_TIMEOUT_MS

    internal fun candidatesWithin(
        nodes: List<GfVpnNode>,
        selection: String,
        probe: GfVpnLatencyProbe,
        timeoutMillis: Long,
    ): List<GfVpnNode> {
        val filtered = filter(nodes, selection)
        if (filtered.size == 1) return filtered
        val snapshot = rankSnapshot(filtered, probe, timeoutMillis)
        return snapshot.reachable.map { it.first } + snapshot.unknown
    }
}

/** Try independent addresses before spending the retry budget on aliases of the same upstream. */
internal fun distinctUpstreamsFirst(
    attempts: List<Pair<GfVpnNode, GfVpnNode>>,
): List<Pair<GfVpnNode, GfVpnNode>> {
    val seen = mutableSetOf<String>()
    val (first, duplicates) = attempts.partition { (_, endpoint) -> seen.add(endpoint.host) }
    return first + duplicates
}
