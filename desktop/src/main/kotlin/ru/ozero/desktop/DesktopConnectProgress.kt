package ru.ozero.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.vpn.linux.linuxLocalAuthorizationErrorCodes

internal enum class DesktopConnectPhase(val labelKey: String) {
    PREPARING("desktop_connect_preparing"),
    ROUTES("desktop_connect_routes"),
    STARTING("desktop_connect_starting"),
    VERIFYING("desktop_connect_verifying"),
}

/** One instance per attempt, including each candidate in Auto mode. */
internal class DesktopConnectProgress(
    engineId: String,
    private val event: (DesktopLogStore.Level, String, String) -> Unit,
    private val exception: (String, String, Throwable) -> Unit,
) {
    private val attempt = attemptSequence.incrementAndGet()
    private val started = System.nanoTime()
    private val cancellationRecorded = AtomicBoolean(false)
    val engine = desktopEngineLogLabel(engineId)
    val evidence = DesktopConnectionEvidence(engineId, attempt, processRunId) { message ->
        try {
            event(DesktopLogStore.Level.INFO, engine, message)
        } catch (loggingFailure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Connection", "Record connection proof", loggingFailure)
        }
    }
    var phase by mutableStateOf(DesktopConnectPhase.PREPARING)
        private set

    var cancelling by mutableStateOf(false)
        private set

    fun requestCancellation() {
        if (!cancellationRecorded.compareAndSet(false, true)) return
        cancelling = true
        report("cancel_requested")
    }

    fun advance(next: DesktopConnectPhase) {
        phase = next
        report("begin")
    }

    fun trace(start: () -> CompletableFuture<DesktopEngineStartOutcome>): CompletableFuture<DesktopEngineStartOutcome> {
        report("begin")
        val future = try {
            start()
        } catch (failure: Throwable) {
            finish(null, failure)
            throw failure
        }
        // Observe the original future without changing its cancellation or exception semantics.
        future.whenComplete(::finish)
        return future
    }

    private fun finish(result: DesktopEngineStartOutcome?, failure: Throwable?) {
        evidence.finish()
        when {
            isStartCancellation(failure) || result == DesktopEngineStartOutcome.Cancelled -> report("cancelled")
            failure != null -> report("failed", safeCode(linuxHelperFailureDetails(failure)?.errorCode), failure)
            result is DesktopEngineStartOutcome.Failed ->
                report("failed", "${safeCode(result.errorCode)} cleanup=${result.cleanupComplete}")
            result == DesktopEngineStartOutcome.Started -> report("completed")
            else -> report("rejected")
        }
    }

    private fun report(outcome: String, code: String? = null, failure: Throwable? = null) {
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val detail = code?.let { " code=$it" } ?: ""
        val message = "connect phase=$phase outcome=$outcome$detail" +
            " attempt=$attempt run=$processRunId elapsedMs=$elapsed"
        try {
            if (failure == null) {
                val warn = outcome == "failed" || outcome == "rejected"
                event(if (warn) DesktopLogStore.Level.WARN else DesktopLogStore.Level.INFO, engine, message)
            } else {
                exception(engine, message, failure)
            }
        } catch (loggingFailure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Connection", "Record connection phase", loggingFailure)
        }
    }
}

private val attemptSequence = AtomicLong()
private val processRunId = UUID.randomUUID().toString().replace("-", "").take(12)
internal val desktopConnectionRunId: String get() = processRunId

// Do not put arbitrary helper response text, profile names or endpoints in phase events.
// Keep the complete code= field below the log sanitizer's opaque-token threshold.
private fun safeCode(code: String?): String = when (code) {
    "AUTH_AGENT_DISPLAY_UNAVAILABLE" -> "AUTH_NO_DISPLAY"
    "AUTH_AGENT_REGISTRATION_FAILED" -> "AUTH_REGISTRATION_FAILED"
    "AUTH_AGENT_REQUEST_REJECTED" -> "AUTH_REQUEST_REJECTED"
    "AUTH_AGENT_AUTHENTICATION_FAILED" -> "AUTH_AGENT_AUTH_FAILED"
    "SYSTEM_DIRECTORY_UNAVAILABLE" -> "SYSTEM_DIR_UNAVAILABLE"
    "SYSTEM_COMPONENT_UNAVAILABLE" -> "SYSTEM_COMPONENT_MISSING"
    "DNS_REVERSE_MAPPING_INVALID" -> "DNS_REVERSE_MAP_INVALID"
    else -> code?.takeIf { it in connectionErrorCodes } ?: "START_FAILED"
}

private val connectionErrorCodes = linuxLocalAuthorizationErrorCodes + setOf(
    "START_CANCELLED", "ROUTE_CONFLICT", "ROUTING_POLICY_UNVERIFIED", "SESSION_NOT_ACTIVE", "EGRESS_UNREACHABLE",
    "RESOLVER_UNAVAILABLE", "RESOLVER_ACCESS_DENIED", "TUN_UNAVAILABLE", "FPTN_TUN_ADDRESS_CONFLICT",
    "TOOL_UNSUPPORTED",
    "WORKER_START_FAILED", "SYSTEM_DIRECTORY_UNAVAILABLE", "SYSTEM_COMPONENT_UNAVAILABLE", "SYSTEM_COMPONENT_UNTRUSTED",
    "STATE_UNAVAILABLE", "ROUTES_UNAVAILABLE", "DNS_SETUP_FAILED", "ROUTE_TABLE_IN_USE", "PORT_IN_USE",
    "SESSION_ACTIVE",
    "STALE_SESSION", "INSTALLATION_INVALID", "WARP_HANDSHAKE_TIMEOUT", "ENGINE_START_FAILED", "VPN_HANDOVER_FAILED",
    "ROUTE_SETUP_FAILED", "DNS_REDIRECT_FAILED", "DNS_REVERSE_MAPPING_INVALID", "DEPENDENCY_MISSING",
)
