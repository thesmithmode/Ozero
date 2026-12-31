package ru.ozero.desktop.session

import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.safeUrnetworkJournalFailure
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal data class DesktopConnectionLogEvent(
    val level: DesktopLogStore.Level,
    val component: String,
    val message: String,
    val failure: Throwable? = null,
)

internal data class DesktopConnectionTransition(
    val events: List<DesktopConnectionLogEvent>,
    val profileError: String? = null,
)

internal fun desktopConnectionTransition(
    previous: DesktopEngineSnapshots,
    next: DesktopEngineSnapshots,
): DesktopConnectionTransition {
    val singbox = singboxEvent(previous, next)
    val proxy = proxyEvent(previous, next)
    val events = listOfNotNull(
        singbox,
        warpEvent(previous, next),
        fptnEvent(previous, next),
        urNetworkEvent(previous, next),
        proxy,
        byeDpiEvent(previous, next),
    )
    val singboxError = (next.singbox.errorMessage ?: PROXY_FAILED).takeIf {
        singbox != null && next.singbox.diagnosticFailure != null
    }
    val proxyFailed = next.proxy.state == DesktopVpnController.State.FAILED || proxy?.failure != null
    val proxyError = (next.proxy.errorMessage ?: PROXY_FAILED).takeIf { proxy != null && proxyFailed }
    return DesktopConnectionTransition(events, proxyError ?: singboxError)
}

private fun singboxEvent(previous: DesktopEngineSnapshots, next: DesktopEngineSnapshots): DesktopConnectionLogEvent? {
    val value = next.singbox
    val old = previous.singbox
    if (listOf(value.state, value.errorMessage, value.diagnosticFailure) ==
        listOf(old.state, old.errorMessage, old.diagnosticFailure)
    ) {
        return null
    }
    return event(
        "sing-box",
        value.state == DesktopVpnController.State.FAILED,
        value.errorMessage,
        value.diagnosticFailure,
        "sing-box connection failed",
        value.errorMessage ?: value.state.name,
    )
}

private fun warpEvent(previous: DesktopEngineSnapshots, next: DesktopEngineSnapshots): DesktopConnectionLogEvent? {
    val value = next.warp
    val old = previous.warp
    if (listOf(value.state, value.errorMessage, value.diagnosticFailure) ==
        listOf(old.state, old.errorMessage, old.diagnosticFailure)
    ) {
        return null
    }
    return event(
        "WARP",
        value.state == DesktopWarpConnection.State.FAILED,
        value.errorMessage,
        value.diagnosticFailure,
        "WARP connection failed",
        value.errorMessage ?: value.state.name,
    )
}

private fun fptnEvent(previous: DesktopEngineSnapshots, next: DesktopEngineSnapshots): DesktopConnectionLogEvent? {
    val value = next.fptn
    val old = previous.fptn
    if (listOf(value.state, value.operationPending, value.errorMessage, value.diagnosticFailure) ==
        listOf(old.state, old.operationPending, old.errorMessage, old.diagnosticFailure)
    ) {
        return null
    }
    val cleanup = if (value.operationPending) "; operation pending" else ""
    val error = value.errorMessage?.let { "; $it" }.orEmpty()
    return event(
        "FPTN",
        value.state == DesktopVpnController.State.FAILED,
        value.errorMessage,
        value.diagnosticFailure,
        "FPTN connection failed",
        "${old.state} -> ${value.state}$cleanup$error",
    )
}

private fun urNetworkEvent(previous: DesktopEngineSnapshots, next: DesktopEngineSnapshots): DesktopConnectionLogEvent? {
    val value = next.urNetwork
    val old = previous.urNetwork
    if (listOf(value.state, value.failure, value.diagnosticFailure) ==
        listOf(old.state, old.failure, old.diagnosticFailure)
    ) {
        return null
    }
    val safeFailure = value.diagnosticFailure?.let(::safeUrnetworkJournalFailure)
    val error = value.failure?.let { "; URnetwork connection failed" }.orEmpty()
    return event(
        "URnetwork",
        value.state == UrnetworkDesktopConnection.State.FAILED,
        safeFailure?.message,
        safeFailure,
        "URnetwork connection failed",
        "${old.state} -> ${value.state}$error",
    )
}

private fun proxyEvent(previous: DesktopEngineSnapshots, next: DesktopEngineSnapshots): DesktopConnectionLogEvent? {
    val value = next.proxy
    val old = previous.proxy
    if (listOf(value.state, value.errorMessage, value.diagnosticFailure) ==
        listOf(old.state, old.errorMessage, old.diagnosticFailure)
    ) {
        return null
    }
    val stopping = value.state == DesktopVpnController.State.STOPPING ||
        value.state == DesktopVpnController.State.STOPPED
    // The runtime retains its last exception for diagnostics even after a successful cleanup retry.
    val currentFailure = value.diagnosticFailure.takeUnless {
        stopping && value.errorMessage == null && it === old.diagnosticFailure
    }
    return event(
        value.engineId ?: value.diagnosticEngineId ?: old.engineId ?: "Proxy engine",
        value.state == DesktopVpnController.State.FAILED,
        value.errorMessage,
        currentFailure,
        "Engine startup failed",
        value.errorMessage ?: value.state.name,
    )
}

private fun byeDpiEvent(previous: DesktopEngineSnapshots, next: DesktopEngineSnapshots): DesktopConnectionLogEvent? {
    if (listOf(next.byeDpiState, next.byeDpiFailure, next.byeDpiDiagnosticFailure) ==
        listOf(previous.byeDpiState, previous.byeDpiFailure, previous.byeDpiDiagnosticFailure)
    ) {
        return null
    }
    return event(
        "ByeDPI",
        next.byeDpiState == DesktopVpnController.State.FAILED,
        next.byeDpiFailure,
        next.byeDpiDiagnosticFailure,
        "Startup failed",
        next.byeDpiFailure ?: next.byeDpiState.name,
    )
}

private fun event(
    component: String,
    failed: Boolean,
    errorMessage: String?,
    diagnosticFailure: Throwable?,
    fallbackFailure: String,
    status: String,
): DesktopConnectionLogEvent = if (diagnosticFailure != null) {
    DesktopConnectionLogEvent(
        DesktopLogStore.Level.ERROR,
        component,
        errorMessage ?: fallbackFailure,
        diagnosticFailure,
    )
} else {
    DesktopConnectionLogEvent(
        if (failed) DesktopLogStore.Level.ERROR else DesktopLogStore.Level.INFO,
        component,
        status,
    )
}

private const val PROXY_FAILED = "Proxy-движок завершился с ошибкой. Проверьте журнал."
