package ru.ozero.desktop.engines.gfvpn

import java.util.concurrent.TimeUnit

/** A bounded in-memory retry round shared across newly staged runtimes, not a persisted server blacklist. */
internal class GfVpnAttemptHistory(private val now: () -> Long = System::nanoTime) {
    private var current: Round? = null

    @Synchronized
    fun begin(
        nodes: List<GfVpnNode>,
        selection: String,
        ipv6Enabled: Boolean,
        addresses: Map<String, List<String>>?,
    ): Round {
        val keys = nodes.associate { node -> node.key to (addresses?.get(node.host) ?: listOf(node.host)).toSet() }
        val previous = current
        val time = now()
        if (previous != null && previous.matches(keys, selection, ipv6Enabled, time)) return previous
        return Round(keys, selection, ipv6Enabled, time).also { current = it }
    }

    internal class Round(
        private val keys: Map<String, Set<String>>,
        private val selection: String,
        private val ipv6Enabled: Boolean,
        private var lastUsedAt: Long,
    ) {
        private val attempted = mutableSetOf<Pair<String, String>>()
        private val endpointCount = keys.values.sumOf(Set<String>::size)

        @Synchronized
        fun matches(keys: Map<String, Set<String>>, selection: String, ipv6Enabled: Boolean, now: Long): Boolean {
            val matches = this.keys == keys &&
                this.selection == selection &&
                this.ipv6Enabled == ipv6Enabled &&
                now - lastUsedAt < ROUND_LIFETIME &&
                attempted.size < endpointCount
            if (matches) lastUsedAt = now
            return matches
        }

        @Synchronized
        fun prioritizeNodes(nodes: List<GfVpnNode>): List<GfVpnNode> = nodes.sortedBy { node ->
            keys[node.key].orEmpty().all { (node.key to it) in attempted }
        }

        @Synchronized
        fun prioritizeAttempts(attempts: List<Pair<GfVpnNode, GfVpnNode>>): List<Pair<GfVpnNode, GfVpnNode>> =
            attempts.sortedBy { (node, runtime) -> (node.key to runtime.host) in attempted }

        @Synchronized
        fun failed(node: GfVpnNode, runtime: GfVpnNode) {
            if (runtime.host in keys[node.key].orEmpty()) attempted += node.key to runtime.host
        }

        @Synchronized
        fun succeeded(node: GfVpnNode, runtime: GfVpnNode) {
            attempted.remove(node.key to runtime.host)
        }
    }

    private companion object {
        val ROUND_LIFETIME = TimeUnit.MINUTES.toNanos(10)
    }
}
