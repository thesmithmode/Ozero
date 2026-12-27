package ru.ozero.desktop.engines.singbox

import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Session-bound cadence and consecutive evidence for a protected automatic connection. */
internal class PolicyAutoWatch {
    private var lastCheck: Long? = null
    private var consecutiveFailures = 0
    var active = false
        private set

    fun verified(now: Long) {
        lastCheck = now
        consecutiveFailures = 0
        active = false
    }

    fun invalidate() {
        active = false
        consecutiveFailures = 0
    }

    fun due(now: Long): Boolean = lastCheck?.let { now - it >= INTERVAL } == true

    fun start(now: Long) {
        lastCheck = now
        consecutiveFailures = 0
        active = true
    }

    fun record(result: LinuxPolicyProbeResult): LinuxPolicyProbeResult {
        if (!active) return result
        val reason = when (result) {
            is LinuxPolicyProbeResult.Failed -> result.reason
            is LinuxPolicyProbeResult.Unavailable -> result.reason.takeIf {
                result.kind == LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE
            }
            is LinuxPolicyProbeResult.Verified -> null
        }
        consecutiveFailures = if (reason == LinuxPolicyProbeResult.Reason.NETWORK ||
            reason == LinuxPolicyProbeResult.Reason.TIMEOUT
        ) {
            consecutiveFailures + 1
        } else {
            0
        }
        return if (consecutiveFailures >= REQUIRED_FAILURES && result is LinuxPolicyProbeResult.Unavailable) {
            LinuxPolicyProbeResult.Failed(result.message, reason)
        } else {
            result
        }
    }

    fun allowsLoss(): Boolean = !active || consecutiveFailures >= REQUIRED_FAILURES

    private companion object {
        val INTERVAL = TimeUnit.MINUTES.toNanos(1)
        const val REQUIRED_FAILURES = 3
    }
}

/** Admission for a fresh periodic episode, separate from retries already in progress. */
internal fun DesktopPolicyRuntime.PolicySession.periodicAutoDue(
    enabled: Boolean, protected: Boolean, verified: Boolean, revisions: List<String?>, now: PolicyTime,
): Boolean = enabled &&
    protected &&
    everVerified &&
    autoWatch.due(now.nano) &&
    (verified || networkRecovery == PolicyNetworkRecovery.EXHAUSTED) &&
    proof.startupCurrent(revisions) &&
    probe?.isCompleted != false &&
    networkProof.hasCapacity(now)

internal fun DesktopPolicyRuntime.PolicySession.startPeriodicAuto(now: PolicyTime) {
    autoWatch.start(now.nano)
    networkProof.changed(now)
    networkRecovery = PolicyNetworkRecovery.RECOVERING
}
