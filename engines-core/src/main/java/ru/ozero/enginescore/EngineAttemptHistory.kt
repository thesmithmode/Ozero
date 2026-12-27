package ru.ozero.enginescore

import java.util.concurrent.TimeUnit

/** Transient engine outcomes scoped to an opaque, non-sensitive network identity. */
class EngineAttemptHistory(private val now: () -> Long = System::nanoTime) {
    private data class NetworkState(
        val failures: MutableMap<EngineId, Long> = mutableMapOf(),
        var success: Pair<EngineId, Long>? = null,
    )

    private val networks = linkedMapOf<Any, NetworkState>()

    @Synchronized
    fun candidates(network: Any, ordered: List<EngineId>): List<EngineId> {
        val time = now()
        val state = networks[network] ?: return ordered
        expire(state, time)
        return ordered.filterNot { it in state.failures }
    }

    @Synchronized
    fun failed(network: Any, engine: EngineId) {
        val state = stateFor(network)
        val time = now()
        expire(state, time)
        state.failures[engine] = time
        if (state.success?.first == engine) state.success = null
    }

    @Synchronized
    fun succeeded(network: Any, engine: EngineId) {
        val state = stateFor(network)
        val time = now()
        expire(state, time)
        state.failures.remove(engine)
        state.success = engine to time
    }

    @Synchronized
    fun lastSucceeded(network: Any): EngineId? {
        val state = networks[network] ?: return null
        expire(state, now())
        return state.success?.first
    }

    /** Forget outcomes after configuration changes, without keeping configuration data. */
    @Synchronized
    fun clear(network: Any, engine: EngineId) {
        val state = networks[network] ?: return
        state.failures.remove(engine)
        if (state.success?.first == engine) state.success = null
    }

    @Synchronized
    fun clearAll() {
        networks.clear()
    }

    private fun stateFor(network: Any): NetworkState {
        networks[network]?.let { return it }
        while (networks.size >= MAX_NETWORKS) networks.remove(networks.keys.first())
        return NetworkState().also { networks[network] = it }
    }

    private fun expire(state: NetworkState, time: Long) {
        state.failures.entries.removeAll { time - it.value >= LIFETIME }
        if (state.success?.let { time - it.second >= LIFETIME } == true) state.success = null
    }

    private companion object {
        val LIFETIME = TimeUnit.MINUTES.toNanos(10)
        const val MAX_NETWORKS = 16
    }
}
