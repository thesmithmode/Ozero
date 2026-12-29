package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.SERVICE_STOPPED

private const val ERROR_EXCEPTION_IN_SERVICE = 1064
private const val ERROR_OPERATION_ABORTED = 995

internal fun recoverStartup(
    leases: WindowsNetworkLeaseService,
    journal: WindowsNetworkServiceJournal,
    recoverHev: () -> Unit,
    recoverWarp: () -> Unit,
    recoverNetwork: () -> Unit,
    retryDelay: () -> Unit,
    reportStatus: (Int, Int, Int, Int) -> Unit,
): Boolean {
    try {
        WindowsNetworkServiceStartupRecovery(retryDelay = retryDelay).recover(
            recover = { recoverStartupStages(leases, journal, recoverHev, recoverWarp, recoverNetwork) },
            onFailure = { failure ->
                runCatching { journal.recordFailure("RECOVERY", failure) }
            },
        )
    } catch (failure: InterruptedException) {
        reportStartupFailure(journal, failure, ERROR_OPERATION_ABORTED, reportStatus)
        Thread.currentThread().interrupt()
        return false
    } catch (failure: Throwable) {
        reportStartupFailure(journal, failure, ERROR_EXCEPTION_IN_SERVICE, reportStatus)
        return false
    }
    return true
}

private fun reportStartupFailure(
    journal: WindowsNetworkServiceJournal,
    failure: Throwable,
    exitCode: Int,
    reportStatus: (Int, Int, Int, Int) -> Unit,
) {
    runCatching { journal.recordFailure("STARTUP", failure) }
    // Keep protected state for the next service start.
    reportStatus(SERVICE_STOPPED, 0, 0, exitCode)
}

private fun recoverStartupStages(
    leases: WindowsNetworkLeaseService,
    journal: WindowsNetworkServiceJournal,
    recoverHev: () -> Unit,
    recoverWarp: () -> Unit,
    recoverNetwork: () -> Unit,
) {
    leases.recoverBeforeAcceptingClients(
        recoverHevProcesses = {
            runRecoveryStep(journal, "HEV_RECOVERY_BEGIN", "HEV_RECOVERY_COMPLETE", recoverHev)
        },
        recoverWarpTunnel = {
            runRecoveryStep(journal, "WARP_RECOVERY_BEGIN", "WARP_RECOVERY_COMPLETE", recoverWarp)
        },
        recoverNetworkState = {
            runRecoveryStep(journal, "NETWORK_RECOVERY_BEGIN", "NETWORK_RECOVERY_COMPLETE", recoverNetwork)
        },
    )
}

private fun runRecoveryStep(
    journal: WindowsNetworkServiceJournal,
    begin: String,
    complete: String,
    action: () -> Unit,
) {
    runCatching { journal.recordStartupStage(begin) }
    action()
    runCatching { journal.recordStartupStage(complete) }
}
