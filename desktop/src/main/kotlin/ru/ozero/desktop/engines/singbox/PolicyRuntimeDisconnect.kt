package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics

/** Releases classifier and target resources while retaining any guard needed for transfer. */
internal class PolicyRuntimeDisconnect(
    private val runtime: DesktopPolicyRuntime,
    private val result: CompletableFuture<Boolean>,
    private val transferFrom: PolicySession?,
    private val retainGuard: Boolean,
) {
    fun schedule() {
        runtime.executor.execute { stop() }
    }

    private fun stop() = with(runtime) {
        var stopped = false
        try {
            val active = synchronized(lock) { runner }
            if (transferFrom != null) autoProtection.beforeTransfer()
            if (!retainGuard) autoProtection.beforeStop()
            active?.close()
            if (active == null || active.state() == SingboxPolicyTunRunner.State.Stopped) {
                stopped = cleanupStoppedRunner()
            } else {
                synchronized(lock) {
                    val failed = active.state() as? SingboxPolicyTunRunner.State.Failed
                    errorMessage = DesktopConnectionDiagnostics.sanitizeFailure(
                        failed?.failure ?: failed?.message?.let { IllegalStateException(it) },
                        "Policy route cleanup failed; retry disconnect.",
                    )
                    diagnostics.record(failed?.failure)
                }
            }
        } catch (failure: Throwable) {
            synchronized(lock) {
                errorMessage = DesktopConnectionDiagnostics.sanitizeFailure(
                    failure,
                    "Policy route cleanup failed; retry disconnect.",
                )
                diagnostics.record(failure)
            }
        } finally {
            synchronized(lock) {
                if (stopped) runCatching { resetRouteEvents() }
                operationPending = false
                disconnecting = false
            }
            result.complete(stopped)
        }
        Unit
    }

    private fun cleanupStoppedRunner(): Boolean = with(runtime) {
        val remaining = synchronized(lock) { pendingTargets }
        val retainedTargets = closeUnownedTargets(remaining, diagnostics::record)
        synchronized(lock) {
            runner = null
            pendingTargets = retainedTargets
        }
        if (retainedTargets.isEmpty() && !retainGuard) autoProtection.release()
        if (retainedTargets.isEmpty() && transferFrom != null) autoProtection.transfer(transferFrom)
        synchronized(lock) {
            val stopped = retainedTargets.isEmpty() && (!autoProtection.held || transferFrom != null)
            if (stopped) {
                if (!autoProtection.held) engineId = null
                liveEngineIds = emptyList()
                activeProxyEndpoint = null
                verified = false
            }
            errorMessage = when {
                autoProtection.held && retainedTargets.isEmpty() ->
                    "Проверьте состояние защиты. Для завершения нажмите «Отключить»."
                stopped -> null
                else -> "Policy target cleanup failed; retry disconnect."
            }
            stopped
        }
    }
}
