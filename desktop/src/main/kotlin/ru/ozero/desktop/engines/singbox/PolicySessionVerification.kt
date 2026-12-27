package ru.ozero.desktop.engines.singbox

import kotlinx.coroutines.Job
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Session proof transitions are serialized by the runtime lock. */
internal fun DesktopPolicyRuntime.PolicySession.confirmStartupProof(
    result: LinuxPolicyProbeResult?, revisions: List<String?>, now: PolicyTime, nextGeneration: () -> Long,
): Boolean {
    proof.started = true
    val current = proof.startupCurrent(revisions) &&
        networkProof.current(probeNetworkGeneration, now, false)
    val verified = current && (result is LinuxPolicyProbeResult.Verified || result == null && !proof.hasReaders())
    val proofResult = if (current && (result != null || !proof.hasReaders())) {
        result
    } else {
        LinuxPolicyProbeResult.Unavailable("Соединение требует повторной проверки.")
    }
    evidence = DesktopPolicyRuntime.PolicySession.Evidence(nextGeneration(), proofResult)
    if (verified && result is LinuxPolicyProbeResult.Verified) {
        everVerified = true
        autoWatch.verified(now.nano)
    }
    return verified
}

internal fun DesktopPolicyRuntime.PolicySession.completeProof(
    result: LinuxPolicyProbeResult, now: PolicyTime, nextGeneration: () -> Long,
): Boolean {
    if (probeNetworkClaimed) {
        networkProof.finish(probeNetworkGeneration, now, result is LinuxPolicyProbeResult.Verified)
    }
    networkRecovery = networkProof.recovery(now)
    val recorded = autoWatch.record(result)
    evidence = DesktopPolicyRuntime.PolicySession.Evidence(nextGeneration(), recorded)
    val verified = result is LinuxPolicyProbeResult.Verified
    if (verified) {
        everVerified = true
        autoWatch.verified(now.nano)
    }
    return verified
}

/** Session-local proof state; callers serialize decisions with the runtime lock. */
internal fun DesktopPolicyRuntime.PolicySession.claimRecheck(
    revisions: List<String?>, job: Job?, networkNow: PolicyTime,
): Boolean {
    if (probe?.isCompleted == false) return false
    val now = networkNow.nano
    val revisionClaimable = proof.claimable(now, revisions)
    val networkClaimable = (proof.startupCurrent(revisions) || revisionClaimable) &&
        networkProof.claimable(networkNow)
    if (!revisionClaimable && !networkClaimable) return false
    if (job == null) return true
    if (revisionClaimable) proof.claim(now)
    if (networkClaimable) networkProof.claim(networkNow)
    proof.capture(revisions)
    probe = job
    probeNetworkGeneration = networkProof.generation
    probeNetworkClaimed = networkClaimable
    return true
}


internal fun DesktopPolicyRuntime.PolicySession.invalidateStaleProof(
    verified: Boolean, revisions: List<String?>, nextGeneration: () -> Long,
): Boolean {
    if (!proof.matches(revisions)) autoWatch.invalidate()
    if (verified && !proof.matches(revisions)) {
        evidence = DesktopPolicyRuntime.PolicySession.Evidence(
            nextGeneration(),
            LinuxPolicyProbeResult.Unavailable("Соединение требует повторной проверки."),
        )
        return false
    }
    return verified
}
