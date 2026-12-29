package ru.ozero.desktop.vpn.windows.service

internal class BrokerRequestHandler(
    private val leases: WindowsNetworkBrokerOperations,
    private val journal: WindowsNetworkServiceJournal,
    private val authenticatedCaller: WindowsPipeCaller,
    private val request: WindowsNetworkBrokerProtocol.Request,
) {
    private var warpFailureCode = 0

    private fun recordStartupStage(stage: WindowsWarpStartupStage) {
        val hasPendingJournalCheckpoint = warpFailureCode > 14
        val isPendingJournalFailure = stage == WindowsWarpStartupStage.FAILED_PENDING_JOURNAL
        if (stage.responseCode != 0 && !(isPendingJournalFailure && hasPendingJournalCheckpoint)) {
            warpFailureCode = stage.responseCode
        }
    }

    fun execute(): WindowsNetworkBrokerProtocol.Response {
        val result = RequestResult()
        when (request) {
            is WindowsNetworkBrokerProtocol.Request.Start,
            is WindowsNetworkBrokerProtocol.Request.StartWarp,
            is WindowsNetworkBrokerProtocol.Request.StartHev,
            is WindowsNetworkBrokerProtocol.Request.TransferHevToGuard,
            is WindowsNetworkBrokerProtocol.Request.StopHevGuard,
            is WindowsNetworkBrokerProtocol.Request.StartPacket,
            is WindowsNetworkBrokerProtocol.Request.StopPacket -> executeTunnel(result)
            is WindowsNetworkBrokerProtocol.Request.PrepareClassifier,
            is WindowsNetworkBrokerProtocol.Request.ClassifierState,
            is WindowsNetworkBrokerProtocol.Request.RegisterClassifier,
            is WindowsNetworkBrokerProtocol.Request.StopClassifier,
            is WindowsNetworkBrokerProtocol.Request.StartDirect,
            is WindowsNetworkBrokerProtocol.Request.StopDirect -> executeDirect(result)
            is WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy,
            is WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy,
            is WindowsNetworkBrokerProtocol.Request.Stop,
            is WindowsNetworkBrokerProtocol.Request.PermitWarpFlow,
            is WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow,
            is WindowsNetworkBrokerProtocol.Request.Health,
            is WindowsNetworkBrokerProtocol.Request.VerifyLease -> executeLease(result)
        }
        return WindowsNetworkBrokerProtocol.Response(
            request.requestId, ok = true,
            tunnelInterfaceName = result.tunnelInterfaceName, processExitCode = result.processExitCode,
        )
    }

    private fun executeTunnel(result: RequestResult) {
        when (request) {
            is WindowsNetworkBrokerProtocol.Request.Start -> {
                require(request.plan.warpTelegramRoutes.isEmpty()) { "Retired WARP scoped policy is unavailable" }
                leases.start(authenticatedCaller, request.leaseId, request.plan)
            }
            is WindowsNetworkBrokerProtocol.Request.StartWarp -> result.tunnelInterfaceName = leases.startWarp(
                authenticatedCaller, request.leaseId, request.configIni, request.bypassLan, request.egressOnly,
                onStartupStage = ::recordStartupStage,
            )
            is WindowsNetworkBrokerProtocol.Request.StartHev -> {
                require(request.routePlan.warpTelegramRoutes.isEmpty()) { "Retired WARP scoped policy is unavailable" }
                leases.startHev(authenticatedCaller, request)
            }
            is WindowsNetworkBrokerProtocol.Request.TransferHevToGuard ->
                leases.transferHevToGuard(authenticatedCaller, request.leaseId)
            is WindowsNetworkBrokerProtocol.Request.StopHevGuard ->
                leases.stopHevGuard(authenticatedCaller, request.leaseId)
            is WindowsNetworkBrokerProtocol.Request.StartPacket ->
                leases.startPacket(authenticatedCaller, request.leaseId, request.kind)
            is WindowsNetworkBrokerProtocol.Request.StopPacket ->
                leases.stopPacket(authenticatedCaller, request.leaseId)
            else -> error("Unexpected tunnel request")
        }
    }

    private fun executeDirect(result: RequestResult) {
        when (request) {
            is WindowsNetworkBrokerProtocol.Request.PrepareClassifier ->
                checkNotNull(leases.directOperations).prepare(authenticatedCaller, request.leaseId)
            is WindowsNetworkBrokerProtocol.Request.ClassifierState -> {
                result.processExitCode = checkNotNull(leases.directOperations)
                    .state(authenticatedCaller, request.leaseId).wireCode
            }
            is WindowsNetworkBrokerProtocol.Request.RegisterClassifier ->
                checkNotNull(leases.directOperations).register(authenticatedCaller, request.leaseId, request.processId)
            is WindowsNetworkBrokerProtocol.Request.StopClassifier ->
                checkNotNull(leases.directOperations).stopClassifier(authenticatedCaller, request.leaseId)
            is WindowsNetworkBrokerProtocol.Request.StartDirect ->
                checkNotNull(leases.directOperations).start(authenticatedCaller, request)
            is WindowsNetworkBrokerProtocol.Request.StopDirect ->
                checkNotNull(leases.directOperations).stop(authenticatedCaller, request.leaseId, request.flowId)
            else -> error("Unexpected direct request")
        }
    }

    private fun executeLease(result: RequestResult) {
        when (request) {
            is WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy ->
                throw IllegalArgumentException("Retired WARP scoped policy is unavailable")
            is WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy ->
                leases.detachWarpPolicy(authenticatedCaller, request.leaseId, request.attachmentId)
            is WindowsNetworkBrokerProtocol.Request.Stop -> leases.stop(authenticatedCaller, request.leaseId)
            is WindowsNetworkBrokerProtocol.Request.PermitWarpFlow ->
                throw IllegalArgumentException("Retired WARP scoped flow is unavailable")
            is WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow ->
                leases.releaseWarpFlow(authenticatedCaller, request.leaseId, request.flowId)
            is WindowsNetworkBrokerProtocol.Request.Health -> {
                result.processExitCode = leases.hevExitCode(authenticatedCaller, request.leaseId)
            }
            is WindowsNetworkBrokerProtocol.Request.VerifyLease -> {
                result.tunnelInterfaceName = leases.verifyLease(authenticatedCaller, request.leaseId, request.kind)
            }
            else -> error("Unexpected broker request")
        }
    }

    fun failureResponse(failure: Throwable): WindowsNetworkBrokerProtocol.Response {
        val genericCode = when (failure) {
            is SecurityException -> 2
            is IllegalArgumentException -> {
                if (warpFailureCode != 0) runCatching { journal.recordFailure("WARP_START", failure) }
                2
            }
            else -> {
                val category = if (warpFailureCode != 0) "WARP_START" else "REQUEST"
                runCatching { journal.recordFailure(category, failure) }
                1
            }
        }
        val warpError = request is WindowsNetworkBrokerProtocol.Request.StartWarp && warpFailureCode in 10..26
        return WindowsNetworkBrokerProtocol.Response(
            request.requestId, ok = false, errorCode = if (warpError) warpFailureCode else genericCode,
        )
    }
}

private class RequestResult {
    var tunnelInterfaceName: String? = null
    var processExitCode: Int? = null
}
