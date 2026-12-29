package ru.ozero.desktop.engines.singbox

import kotlinx.coroutines.Job
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession

/** Claims a probe for the current policy session under the runtime lock. */
internal fun DesktopPolicyRuntime.attachProbe(session: PolicySession, job: Job): Boolean {
    val revisions = session.proof.revisions()
    return synchronized(lock) {
        val runtimeBusy = verified || operationPending || isClosedForProbe
        if (policySession !== session || session.probe != null || runtimeBusy) {
            return@synchronized false
        }
        session.probe = job
        session.probeNetworkGeneration = session.networkProof.generation
        session.proof.capture(revisions)
        true
    }
}

internal fun DesktopPolicyRuntime.isPeriodicProbe(session: PolicySession, job: Job): Boolean = synchronized(lock) {
    policySession === session && session.probe === job && session.autoWatch.active
}
