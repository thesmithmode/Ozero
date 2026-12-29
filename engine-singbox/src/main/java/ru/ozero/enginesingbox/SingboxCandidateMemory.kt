package ru.ozero.enginesingbox

import ru.ozero.singboxfmt.SingboxCandidateHistory
import ru.ozero.singboxroom.entity.ProxyProfile
import java.security.MessageDigest

data class SingboxNetworkSnapshot(val network: Any?, val generation: Long)

class SingboxCandidateMemory(
    private val clock: () -> Long = System::nanoTime,
    private val network: () -> SingboxNetworkSnapshot,
) {
    private val history = SingboxCandidateHistory(clock, capacity = SingboxEngine.MAX_AUTO_PROFILE_SCAN)

    fun begin(ipv6: Boolean): SingboxCandidateHistory.Session {
        val snapshot = network()
        return history.begin(snapshot.identity(), snapshot.generation, ipv6)
    }

    fun startProbe(session: SingboxCandidateHistory.Session, profile: ProxyProfile): SingboxCandidateHistory.Probe? =
        history.startProbe(session, profile.groupId, profile.version())

    fun success(probe: SingboxCandidateHistory.Probe, ipv6: Boolean, current: ProxyProfile?) {
        val snapshot = network()
        history.success(probe, snapshot.identity(), snapshot.generation, ipv6, current?.groupId, current?.version())
    }

    fun failure(probe: SingboxCandidateHistory.Probe, ipv6: Boolean, current: ProxyProfile?) {
        val snapshot = network()
        history.failure(probe, snapshot.identity(), snapshot.generation, ipv6, current?.groupId, current?.version())
    }

    fun cancel(session: SingboxCandidateHistory.Session) = history.cancel(session)

    fun prioritize(profiles: List<ProxyProfile>, limit: Int, ipv6: Boolean): List<ProxyProfile> {
        val initial = network()
        val session = history.begin(initial.identity(), initial.generation, ipv6)
        return try {
            val ordered = history.prioritize(session, profiles, limit, ProxyProfile::groupId) { it.version() }
            if (initial == network()) ordered else profiles.take(limit.coerceAtLeast(0))
        } finally {
            cancel(session)
        }
    }

    private fun ProxyProfile.version(): ProfileVersion = ProfileVersion(
        id,
        protocolType,
        MessageDigest.getInstance("SHA-256").digest(beanBlob).toList(),
    )

    private data class ProfileVersion(val id: Long, val protocol: Int, val blobHash: List<Byte>)

    private fun SingboxNetworkSnapshot.identity(): NetworkIdentity? =
        network?.let { NetworkIdentity(it, generation) }

    private data class NetworkIdentity(val network: Any, val generation: Long)
}
