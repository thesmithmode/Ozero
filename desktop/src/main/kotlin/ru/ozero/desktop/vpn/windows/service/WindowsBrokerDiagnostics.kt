package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

internal fun WindowsBrokerLease.checkBrokerHealth(reportStage: (String) -> Unit) {
    reportStage("active-lease-health-entered")
    try {
        healthCheck()
    } catch (failure: Throwable) {
        reportStage("active-lease-health-failed")
        throw failure
    }
    reportStage("active-lease-health-returned")
}

internal fun checkBrokerHealth(
    requestId: UUID,
    reportStage: (String) -> Unit,
    pipeFactory: ((String) -> Unit) -> WindowsNetworkBrokerTransport,
) {
    reportStage("pipe-open-entered")
    val connection = pipeFactory { stage -> reportStage(safePipeOpenStage(stage)) }
    reportStage("pipe-open-returned")
    try {
        connection.exchange(
            WindowsNetworkBrokerProtocol.Request.Health(requestId, UUID.randomUUID()),
            reportStage,
        )
    } catch (failure: Throwable) {
        reportStage("health-check-failed")
        throw failure
    } finally {
        reportStage("pipe-close-entered")
        connection.close()
        reportStage("pipe-closed")
    }
}

internal fun safePipeOpenStage(stage: String): String = when {
    stage == "wait-pipe-entered" -> "broker-pipe-wait-started"
    stage.startsWith("wait-pipe-returned ") -> stage.safeWin32Result("wait-pipe-returned", "broker-pipe-wait")
    stage == "create-pipe-handle-entered" -> "broker-pipe-handle-create-started"
    stage.startsWith("create-pipe-handle-returned ") ->
        stage.safeWin32Result("create-pipe-handle-returned", "broker-pipe-handle-create")
    else -> safeServiceIdentityStage(stage)
}

private fun safeServiceIdentityStage(stage: String): String = when {
    stage == "service-identity-check-entered" -> "broker-service-identity-check-started"
    stage.startsWith("service-identity-pid ") ->
        stage.safeWin32Result("service-identity-pid", "broker-service-pid-query")
    stage.startsWith("service-identity-scm-open ") ->
        stage.safeWin32Result("service-identity-scm-open", "broker-scm-open")
    stage.startsWith("service-identity-scm-service-open ") ->
        stage.safeWin32Result("service-identity-scm-service-open", "broker-scm-service-open")
    stage.startsWith("service-identity-scm-status ") ->
        stage.safeWin32Result("service-identity-scm-status", "broker-scm-service-status")
    stage.startsWith("service-identity-scm-config-size ") -> stage.safeWin32Code("broker-scm-config-size")
    stage.startsWith("service-identity-scm-config ") ->
        stage.safeWin32Result("service-identity-scm-config", "broker-scm-config")
    stage == "service-identity-program-files-present=true" -> "broker-program-files-present"
    stage == "service-identity-program-files-present=false" -> "broker-program-files-missing"
    stage.startsWith("service-identity-scm-matches=true ") -> "broker-service-identity-matched"
    stage.startsWith("service-identity-scm-matches=false ") -> "broker-service-identity-rejected"
    stage == "service-identity-verified" -> "broker-service-identity-verified"
    else -> "broker-pipe-open-stage-unclassified"
}

private fun String.safeWin32Result(prefix: String, stageCode: String): String {
    val result = Regex("^${Regex.escape(prefix)} succeeded=(true|false) ").find(this)?.groupValues?.get(1)
        ?: return "$stageCode-result-unavailable"
    if (result == "true") return "$stageCode-succeeded"
    return safeWin32Code("$stageCode-failed")
}

private fun String.safeWin32Code(stageCode: String): String {
    val errorCode = Regex("win32Error=(\\d+)$").find(this)?.groupValues?.get(1)?.toLongOrNull()
    return if (errorCode != null && errorCode in 0..0xFFFF_FFFEL) {
        "$stageCode-win32-$errorCode"
    } else {
        "$stageCode-win32-unknown"
    }
}
