package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.RoutePlan

internal fun validateWarpPlan(
    backend: WindowsWarpTunnelBackend,
    configIni: String,
    tunnelName: String,
    bypassLan: Boolean,
    egressOnly: Boolean,
    report: (WindowsWarpStartupStage) -> Unit,
): RoutePlan {
    report(WindowsWarpStartupStage.PLAN_VALIDATION_STARTED)
    val plan = try {
        backend.validateAndBuildPlan(configIni, tunnelName, bypassLan, egressOnly).also { validatedPlan ->
            require(
                validatedPlan.interfaceName == tunnelName &&
                    validatedPlan.fwmark == null &&
                    validatedPlan.egressOnly == egressOnly &&
                    validatedPlan.bypassLan == bypassLan,
            ) {
                "Windows WARP backend returned a plan outside its service-owned tunnel identity"
            }
        }
    } catch (failure: Throwable) {
        report(WindowsWarpStartupStage.FAILED_PLAN_VALIDATION)
        throw failure
    }
    report(WindowsWarpStartupStage.PLAN_VALIDATED)
    return plan
}
