package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.isPeriodicProbe
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Called by the local connection monitor. */
internal fun DesktopAppState.scheduleDesktopPolicyRecheck() {
    scheduleDesktopAutoContinuation()
    val probe = policyProbe ?: return
    val owner = autoContinuation.get()
    fun currentAuto(session: DesktopPolicyRuntime.PolicySession): Boolean = owner != null &&
        autoContinuation.get() === owner &&
        owner.session === session &&
        owner.history.isCurrent() &&
        !autoConnectPending &&
        userPreferences.effectiveManualEngineId() == null &&
        engineSwitch.isLatestAttempt(owner.owner)
    policyRuntime.schedulePolicyRecheck(
        probe, coroutineScope, onResult = { recordLinuxProbeReason(it) },
        periodicOwner = ::currentAuto,
        periodicNetwork = { network -> owner?.history?.matchesKnownNetwork(network) == true },
    )
}

internal fun DesktopPolicyRuntime.schedulePolicyRecheck(
    probe: DesktopPolicyProbe,
    scope: CoroutineScope,
    onResult: (LinuxPolicyProbeResult) -> Unit = {},
    periodicOwner: (DesktopPolicyRuntime.PolicySession) -> Boolean = { false },
    periodicNetwork: (List<String>?) -> Boolean = { false },
    physicalNetwork: () -> List<String>? = { DesktopPhysicalNetworkFingerprint.currentForPolicy() },
): Job? {
    val session = currentPolicySession ?: return null
    val periodic = periodicOwner(session)
    if (!recheck(session, periodicAuto = periodic)) return null
    lateinit var task: Job
    task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        val periodicClaim = isPeriodicProbe(session, task)
        val result = probePolicyNetwork(
            probe, session, periodicClaim, periodicOwner, periodicNetwork, physicalNetwork,
        ) ?: return@launch
        currentCoroutineContext().ensureActive()
        if (periodicClaim && !periodicOwner(session)) return@launch
        completeRecheck(session, task, result)
        if (currentPolicySession === session) onResult(result)
    }
    if (!recheck(session, task, periodicAuto = periodic && periodicOwner(session))) {
        task.cancel()
        return null
    }
    task.start()
    return task
}

private suspend fun probePolicyNetwork(
    probe: DesktopPolicyProbe,
    session: DesktopPolicyRuntime.PolicySession,
    periodicClaim: Boolean,
    periodicOwner: (DesktopPolicyRuntime.PolicySession) -> Boolean,
    periodicNetwork: (List<String>?) -> Boolean,
    physicalNetwork: () -> List<String>?,
): LinuxPolicyProbeResult? {
    try {
        val before = physicalNetwork()
        currentCoroutineContext().ensureActive()
        if (periodicClaim && (!periodicOwner(session) || !periodicNetwork(before))) return null
        if (before.isNullOrEmpty()) {
            return LinuxPolicyProbeResult.Unavailable("Не удалось определить физическую сеть для повторной проверки.")
        }
        val evidence = probe.verify(session)
        val after = physicalNetwork()
        currentCoroutineContext().ensureActive()
        if (periodicClaim && (!periodicOwner(session) || !periodicNetwork(after))) return null
        if (after.isNullOrEmpty() || before != after) {
            return LinuxPolicyProbeResult.Unavailable("Физическая сеть изменилась во время проверки.")
        }
        return evidence
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        return LinuxPolicyProbeResult.Unavailable("Не удалось повторно проверить соединение.")
    }
}
