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
    val probe = policyProbe ?: return
    policyRuntime.schedulePolicyRecheck(probe, coroutineScope)
}

internal fun DesktopPolicyRuntime.schedulePolicyRecheck(probe: DesktopPolicyProbe, scope: CoroutineScope): Job? {
    val session = currentPolicySession ?: return null
    if (!recheck(session)) return null
    lateinit var task: Job
    task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        val result = try {
            probe.verify(session)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            LinuxPolicyProbeResult.Unavailable("Не удалось повторно проверить соединение.")
        }
        currentCoroutineContext().ensureActive()
        completeRecheck(session, task, result)
    }
    if (!recheck(session, task)) {
        task.cancel()
        return null
    }
    task.start()
    return task
}
