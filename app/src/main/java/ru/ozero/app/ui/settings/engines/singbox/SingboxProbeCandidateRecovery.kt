package ru.ozero.app.ui.settings.engines.singbox

import kotlinx.coroutines.CancellationException
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile

internal class SingboxProbeCandidateRecovery(private val profileDao: ProxyProfileDao) {
    suspend fun recover(
        profiles: List<ProxyProfile>,
        onProfileCompleted: (Long) -> Unit,
    ): List<Pair<ProxyProfile, AbstractBean>> {
        val rejectedProfiles = mutableListOf<RejectedProfile>()
        val candidates = mutableListOf<Pair<ProxyProfile, AbstractBean>>()
        profiles.forEach { profile ->
            when (val recovered = PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType)) {
                is RecoveryResult.Failure -> {
                    recordRejectedProfile(profile, recovered, rejectedProfiles)
                    onProfileCompleted(profile.id)
                }
                is RecoveryResult.Success -> {
                    if (recovered.bean is ManualProfileBean) {
                        onProfileCompleted(profile.id)
                    } else {
                        candidates += profile to recovered.bean
                    }
                }
            }
        }
        logRejectedProfiles(rejectedProfiles)
        return candidates
    }

    private suspend fun recordRejectedProfile(
        profile: ProxyProfile,
        recovered: RecoveryResult.Failure,
        rejectedProfiles: MutableList<RejectedProfile>,
    ) {
        rejectedProfiles += RejectedProfile(
            protocol = PersistedProtocol.fromId(profile.protocolType)?.label ?: "unknown",
            schema = recovered.detectedSchemas.joinToString("+") { it.name }.ifEmpty { "none" },
            reason = recovered.category.name,
        )
        try {
            profileDao.updateProbeResultIfCurrent(
                expected = profile,
                latency = SingboxProbeService.LATENCY_FAILED,
                error = SingboxProbeService.PROBE_ERROR_UNSUPPORTED,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logProbeFailure("persistUnsupportedProbeResult", error, profile.id)
        }
    }
}

internal suspend fun ProxyProfileDao.updateProbeResultIfCurrent(
    expected: ProxyProfile,
    latency: Int,
    error: String?,
) {
    updateProbeResultIfCurrent(
        id = expected.id,
        protocolType = expected.protocolType,
        beanBlob = expected.beanBlob,
        latency = latency,
        probeError = error,
        lastProbeAt = System.currentTimeMillis(),
    )
}

private data class RejectedProfile(val protocol: String, val schema: String, val reason: String)

private fun logRejectedProfiles(rejectedProfiles: List<RejectedProfile>) {
    if (rejectedProfiles.isEmpty()) return
    val protocols = rejectedProfiles.groupingBy { it.protocol }.eachCount().toStableDiagnosticString()
    val schemas = rejectedProfiles.groupingBy { it.schema }.eachCount().toStableDiagnosticString()
    val reasons = rejectedProfiles.groupingBy { it.reason }.eachCount().toStableDiagnosticString()
    PersistentLoggers.warn(
        "SingboxProbeService",
        "singbox profiles rejected count=${rejectedProfiles.size} " +
            "byProtocol=$protocols bySchema=$schemas byReason=$reasons",
    )
}

private fun Map<String, Int>.toStableDiagnosticString(): String =
    entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value}" }
