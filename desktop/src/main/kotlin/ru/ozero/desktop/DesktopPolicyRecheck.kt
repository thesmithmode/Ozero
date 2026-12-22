package ru.ozero.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

/** Called by the local connection monitor. Traffic probes require changed evidence or a network event. */
internal fun DesktopAppState.scheduleDesktopPolicyRecheck() {
    val session = policyRuntime.currentPolicySession ?: return
    val probe = policyProbe ?: return
    if (!policyRuntime.recheck(session)) return
    lateinit var task: Job
    task = coroutineScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        val result = try {
            probe.verify(session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            LinuxPolicyProbeResult.Unavailable("Не удалось повторно проверить соединение.")
        }
        currentCoroutineContext().ensureActive()
        policyRuntime.completeRecheck(session, task, result)
    }
    if (policyRuntime.recheck(session, task)) task.start() else task.cancel()
}
