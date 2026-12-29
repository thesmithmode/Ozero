package ru.ozero.singboxfmt

/** Process-local hints from individually confirmed probes; never a URLTest winner. */
class SingboxCandidateHistory(
    private val clock: () -> Long = System::nanoTime,
    private val capacity: Int = 256,
) {
    init {
        require(capacity > 0)
    }

    class Session internal constructor(
        internal val network: Any?, internal val generation: Long, internal val ipv6: Boolean,
    )

    class Probe internal constructor(
        internal val session: Session, internal val group: Any, internal val version: Any, internal val started: Long,
    )

    private data class Key(val network: Any, val ipv6: Boolean, val group: Any, val version: Any)
    private data class Result(val success: Boolean, val timestamp: Long)
    private val results = linkedMapOf<Key, Result>()
    private val pending = linkedMapOf<Key, Probe>()
    private val active = linkedSetOf<Session>()

    @Synchronized
    fun begin(network: Any?, networkGeneration: Long, ipv6: Boolean): Session {
        if (active.size >= capacity) cancel(active.first())
        return Session(network, networkGeneration, ipv6).also { active.add(it) }
    }

    @Synchronized
    fun cancel(session: Session) {
        if (active.remove(session)) {
            pending.values.removeAll { it.session === session }
        }
    }

    @Synchronized
    fun startProbe(session: Session, group: Any, profileVersion: Any): Probe? {
        if (session !in active || session.network == null) return null
        val key = Key(session.network, session.ipv6, group, profileVersion)
        pending.remove(key)
        if (pending.size >= capacity) pending.remove(pending.keys.first())
        return Probe(session, group, profileVersion, clock()).also { pending[key] = it }
    }

    fun success(
        probe: Probe, currentNetwork: Any?, currentGeneration: Long, currentIpv6: Boolean,
        currentGroup: Any?, currentProfileVersion: Any?,
    ): Boolean = record(
        probe, currentNetwork, currentGeneration, currentIpv6, currentGroup, currentProfileVersion, true,
    )

    fun failure(
        probe: Probe, currentNetwork: Any?, currentGeneration: Long, currentIpv6: Boolean,
        currentGroup: Any?, currentProfileVersion: Any?,
    ): Boolean = record(
        probe, currentNetwork, currentGeneration, currentIpv6, currentGroup, currentProfileVersion, false,
    )

    @Synchronized
    private fun record(
        probe: Probe, currentNetwork: Any?, currentGeneration: Long, currentIpv6: Boolean,
        currentGroup: Any?, currentProfileVersion: Any?, success: Boolean,
    ): Boolean {
        val session = probe.session
        val key = Key(session.network ?: return false, session.ipv6, probe.group, probe.version)
        if (session !in active || pending[key] !== probe) return false
        pending.remove(key)
        if (currentNetwork != session.network ||
            currentGeneration != session.generation ||
            currentIpv6 != session.ipv6
        ) {
            cancel(session)
            return false
        }
        val now = clock()
        if (currentGroup != probe.group || currentProfileVersion != probe.version) return false
        if (!fresh(probe.started, now)) return false
        results.remove(key)
        results[key] = Result(success, now)
        while (results.size > capacity) results.remove(results.keys.first())
        return true
    }

    @Synchronized
    fun <T> prioritize(
        session: Session, candidates: List<T>, limit: Int, group: (T) -> Any?, profileVersion: (T) -> Any?,
    ): List<T> {
        if (limit <= 0) return emptyList()
        val network = session.network
        if (session !in active || network == null) return candidates.take(limit)
        val now = clock()
        results.values.removeAll { !fresh(it.timestamp, now) }
        val preferred = mutableListOf<T>()
        val remaining = mutableListOf<T>()
        for (candidate in candidates) {
            val candidateGroup = group(candidate)
            val version = profileVersion(candidate)
            val result = if (candidateGroup != null && version != null) {
                results[Key(network, session.ipv6, candidateGroup, version)]
            } else {
                null
            }
            when (result?.success) {
                true -> preferred.add(candidate)
                null -> remaining.add(candidate)
                false -> continue
            }
        }
        return (preferred + remaining).ifEmpty { candidates }.take(limit)
    }

    private fun fresh(start: Long, now: Long): Boolean = (now - start).let { it >= 0 && it < TTL_NANOS }

    private companion object {
        const val TTL_NANOS = 600_000_000_000L
    }
}
