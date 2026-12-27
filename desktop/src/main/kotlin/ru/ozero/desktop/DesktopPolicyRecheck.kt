package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Called by the local connection monitor. Traffic probes require changed evidence or a network event. */
internal fun DesktopAppState.scheduleDesktopPolicyRecheck() {
    scheduleDesktopAutoContinuation()
    val probe = policyProbe ?: return
    policyRuntime.schedulePolicyRecheck(probe, coroutineScope, onResult = { recordLinuxProbeReason(it) })
}

internal fun DesktopPolicyRuntime.schedulePolicyRecheck(
    probe: DesktopPolicyProbe,
    scope: CoroutineScope,
    onResult: (LinuxPolicyProbeResult) -> Unit = {},
    physicalNetwork: () -> List<String>? = { DesktopPhysicalNetworkFingerprint.currentForPolicy() },
): Job? {
    val session = currentPolicySession ?: return null
    if (!recheck(session)) return null
    lateinit var task: Job
    task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        val result = try {
            val before = physicalNetwork()
            currentCoroutineContext().ensureActive()
            if (before.isNullOrEmpty()) {
                LinuxPolicyProbeResult.Unavailable("Не удалось определить физическую сеть для повторной проверки.")
            } else {
                val evidence = probe.verify(session)
                val after = physicalNetwork()
                currentCoroutineContext().ensureActive()
                if (after.isNullOrEmpty() || before != after) {
                    LinuxPolicyProbeResult.Unavailable("Физическая сеть изменилась во время проверки.")
                } else {
                    evidence
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            LinuxPolicyProbeResult.Unavailable("Не удалось повторно проверить соединение.")
        }
        currentCoroutineContext().ensureActive()
        completeRecheck(session, task, result)
        if (currentPolicySession === session) onResult(result)
    }
    if (!recheck(session, task)) {
        task.cancel()
        return null
    }
    task.start()
    return task
}
