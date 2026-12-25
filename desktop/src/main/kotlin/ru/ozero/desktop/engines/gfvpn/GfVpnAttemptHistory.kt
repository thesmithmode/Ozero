package ru.ozero.desktop.engines.gfvpn

import java.util.concurrent.TimeUnit

/** A bounded in-memory retry round shared across newly staged runtimes, not a persisted server blacklist. */
internal class GfVpnAttemptHistory(private val now: () -> Long = System::nanoTime) {
    private val stateLock = Any()
    private var current: Round? = null
    private var lastSucceededCandidate: String? = null
    private var lastSucceededAt = 0L
    private val failedCandidates = mutableMapOf<String, Long>()

    /** Prefer untried candidates on the next start without persisting identities. */
    fun prioritizeCandidates(nodes: List<GfVpnNode>): List<GfVpnNode> {
        val time = now()
        val (failed, succeeded) = synchronized(stateLock) {
            failedCandidates.entries.removeAll { time - it.value >= ROUND_LIFETIME }
            val recentSuccess = lastSucceededCandidate.takeIf { time - lastSucceededAt < ROUND_LIFETIME }
            if (recentSuccess == null) lastSucceededCandidate = null
            failedCandidates.keys.toSet() to recentSuccess
        }
        return nodes.sortedBy { node ->
            when {
                node.key == succeeded && node.key !in failed -> 0
                node.key in failed -> 2
                else -> 1
            }
        }
    }

    /** DNS failures consume this bounded window too; cancellation never calls this method. */
    fun markUnresolved(nodes: List<GfVpnNode>, resolvedHosts: Set<String>) {
        synchronized(stateLock) {
            nodes.filterNot { it.host in resolvedHosts }.forEach { markFailedLocked(it.key, now()) }
        }
    }

    fun begin(
        nodes: List<GfVpnNode>,
        selection: String,
        ipv6Enabled: Boolean,
        addresses: Map<String, List<String>>?,
    ): Round {
        val keys = nodes.associate { node -> node.key to (addresses?.get(node.host) ?: listOf(node.host)).toSet() }
        val time = now()
        val previous = synchronized(stateLock) { current }
        if (previous != null && previous.matches(keys, selection, ipv6Enabled, time)) return previous
        return Round(keys, selection, ipv6Enabled, time, ::markFailed, ::markSucceeded).also {
            synchronized(stateLock) { current = it }
        }
    }

    private fun markFailed(key: String) {
        synchronized(stateLock) { markFailedLocked(key, now()) }
    }

    private fun markSucceeded(key: String) {
        synchronized(stateLock) {
            failedCandidates.remove(key)
            lastSucceededCandidate = key
            lastSucceededAt = now()
        }
    }

    private fun markFailedLocked(key: String, time: Long) {
        if (lastSucceededCandidate == key) {
            lastSucceededCandidate = null
            lastSucceededAt = 0L
        }
        failedCandidates[key] = time
        while (failedCandidates.size > MAX_FAILED_CANDIDATES) {
            failedCandidates.remove(failedCandidates.keys.first())
        }
    }

    internal class Round(
        private val keys: Map<String, Set<String>>,
        private val selection: String,
        private val ipv6Enabled: Boolean,
        private var lastUsedAt: Long,
        private val onFailure: (String) -> Unit,
        private val onSuccess: (String) -> Unit,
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

        fun unreachable(nodes: List<GfVpnNode>) {
            val keysToMark = synchronized(this) { nodes.filter { it.key in keys }.map(GfVpnNode::key) }
            keysToMark.forEach(onFailure)
        }

        fun failed(node: GfVpnNode, runtime: GfVpnNode) {
            val keyToMark = synchronized(this) {
                if (runtime.host in keys[node.key].orEmpty()) {
                    attempted += node.key to runtime.host
                    node.key
                } else {
                    null
                }
            }
            keyToMark?.let(onFailure)
        }

        fun succeeded(node: GfVpnNode, runtime: GfVpnNode) {
            val keyToClear = synchronized(this) {
                if (runtime.host in keys[node.key].orEmpty()) {
                    attempted.remove(node.key to runtime.host)
                    node.key
                } else {
                    null
                }
            }
            keyToClear?.let(onSuccess)
        }
    }

    private companion object {
        val ROUND_LIFETIME = TimeUnit.MINUTES.toNanos(10)
        const val MAX_FAILED_CANDIDATES = 4_096
    }
}
