package ru.ozero.desktop.engines.gfvpn

import java.util.concurrent.TimeUnit

/** A bounded in-memory retry round shared across newly staged runtimes, not a persisted server blacklist. */
internal class GfVpnAttemptHistory(private val now: () -> Long = System::nanoTime) {
    private var current: Round? = null

    @Synchronized
    fun begin(nodes: List<GfVpnNode>, selection: String, ipv6Enabled: Boolean): Round {
        val keys = nodes.mapTo(mutableSetOf(), GfVpnNode::key)
        val previous = current
        val time = now()
        if (previous != null && previous.matches(keys, selection, ipv6Enabled, time)) return previous
        return Round(keys, selection, ipv6Enabled, time).also { current = it }
    }

    internal class Round(
        private val keys: Set<String>,
        private val selection: String,
        private val ipv6Enabled: Boolean,
        private var lastUsedAt: Long,
    ) {
        private val attempted = mutableSetOf<String>()

        @Synchronized
        fun matches(keys: Set<String>, selection: String, ipv6Enabled: Boolean, now: Long): Boolean {
            val matches = this.keys == keys &&
                this.selection == selection &&
                this.ipv6Enabled == ipv6Enabled &&
                now - lastUsedAt < ROUND_LIFETIME &&
                !attempted.containsAll(keys)
            if (matches) lastUsedAt = now
            return matches
        }

        @Synchronized
        fun prioritize(nodes: List<GfVpnNode>): List<GfVpnNode> = nodes.sortedBy { it.key in attempted }

        @Synchronized
        fun failed(node: GfVpnNode) {
            if (node.key in keys) attempted += node.key
        }

        @Synchronized
        fun succeeded(node: GfVpnNode) {
            attempted.remove(node.key)
        }
    }

    private companion object {
        val ROUND_LIFETIME = TimeUnit.MINUTES.toNanos(10)
    }
}
