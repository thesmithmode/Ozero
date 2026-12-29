package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.DesktopSingboxCandidate
import ru.ozero.desktop.engines.singbox.DesktopSingboxCandidateOrder
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.singboxfmt.SingboxCandidateHistory

internal class DesktopSingboxCandidateMemory(
    clock: () -> Long = System::nanoTime,
    private val network: () -> Any?,
) {
    private val history = SingboxCandidateHistory(
        clock, DesktopSubscriptionStore.MAX_GROUPS * DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP,
    )
    private val generation = AtomicLong()

    @Volatile private var recorded: Network? = null

    private data class Network(val identity: Any, val generation: Long)

    fun onPolicyEvent(event: DesktopVpnNetworkChanges.PolicyEvent) {
        if (event == DesktopVpnNetworkChanges.PolicyEvent.NETWORK_CHANGED) networkChanged()
    }

    fun networkChanged() {
        generation.incrementAndGet()
        recorded = null
    }

    private fun snapshot(): Network? {
        val before = generation.get()
        val identity = network() ?: return null
        return Network(identity, before).takeIf { generation.get() == before }
    }

    suspend fun scan(
        targets: List<DesktopSingboxCandidate>,
        ipv6: Boolean,
        current: () -> Boolean,
        run: ((Map<String, DesktopServerProbeResult>) -> Unit) -> Boolean,
    ) {
        val initial = runInterruptible(Dispatchers.IO) { snapshot() }
        val session = history.begin(initial, generation.get(), ipv6)
        val results = mutableMapOf<String, DesktopServerProbeResult>()
        try {
            val probes = targets.associate { (group, profile) ->
                profile.id to history.startProbe(session, group, profile.id)
            }
            val after = runInterruptible(Dispatchers.IO) {
                if (run(results::putAll) && initial != null) snapshot() else null
            }
            if (after == null || after != initial) return
            if (after.generation != generation.get() || !current()) return
            for ((group, profile) in targets) {
                val probe = probes[profile.id] ?: continue
                val result = results[profile.id] ?: continue
                if (record(result, probe, after, ipv6, group, profile.id)) recorded = after
            }
        } finally {
            history.cancel(session)
        }
    }

    private fun record(
        result: DesktopServerProbeResult,
        probe: SingboxCandidateHistory.Probe,
        network: Network,
        ipv6: Boolean,
        group: String,
        id: String,
    ): Boolean = when {
        result.unsupported -> false
        result.isSuccessful && result.reason == null ->
            history.success(probe, network, network.generation, ipv6, group, id)
        result.reason?.confirmedNetworkFailure == true ->
            history.failure(probe, network, network.generation, ipv6, group, id)
        else -> false
    }

    suspend fun orderForStart(): DesktopSingboxCandidateOrder? {
        val expected = recorded ?: return null
        if (runInterruptible(Dispatchers.IO) { snapshot() } != expected) return null
        return { candidates, ipv6 ->
            val session = history.begin(expected, expected.generation, ipv6)
            try {
                val ordered = history.prioritize(session, candidates, candidates.size, { it.first }, { it.second.id })
                if (expected.generation == generation.get()) ordered else candidates
            } finally {
                history.cancel(session)
            }
        }
    }
}
