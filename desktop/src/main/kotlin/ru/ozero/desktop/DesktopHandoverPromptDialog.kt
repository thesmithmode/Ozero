package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle

private class HandoverDialogAttempt {
    val gate = DesktopHandoverRetryGate()
    var control by mutableStateOf<DesktopHandoverRetryControl?>(null)
    var cancelRequested by mutableStateOf(false)
}

@Composable
internal fun DesktopAppState.HandoverPromptDialog() {
    handoverPrompt?.let { prompt ->
        val language = LocalDesktopLanguageTag.current
        val attempt = remember(prompt) { HandoverDialogAttempt() }
        val automatic = canAutomaticallyHandover(prompt)
        fun dismiss() {
            if (handoverPrompt === prompt && !handoverRetryInProgress) {
                handoverPrompt = null
                handoverOperaGuard = null
            }
        }
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text(desktopRouteConflictTitle(prompt, language)) },
            text = {
                HandoverPromptDetails(prompt, automatic, handoverRetryError)
            },
            confirmButton = {
                Button(
                    enabled = !handoverRetryInProgress,
                    onClick = { retryHandoverPrompt(prompt, automatic, attempt) },
                ) {
                    Text(handoverRetryLabel(handoverRetryInProgress, automatic))
                }
            },
            dismissButton = {
                if (handoverRetryInProgress) {
                    TextButton(
                        enabled = !attempt.cancelRequested && attempt.control != null,
                        onClick = { cancelHandoverPrompt(prompt, attempt) },
                    ) {
                        Text(
                            desktopString(
                                if (attempt.cancelRequested) "dialog_handover_cancelling" else "dialog_handover_cancel",
                            ),
                        )
                    }
                } else {
                    TextButton(onClick = ::dismiss) { Text(desktopString("dialog_handover_leave")) }
                }
            },
        )
    }
}

@Composable
internal fun HandoverPromptDetails(prompt: DesktopRouteConflictPrompt, automatic: Boolean, error: String?) {
    val language = LocalDesktopLanguageTag.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(desktopRouteConflictInstructions(prompt, automatic, language))
        error?.let {
            val key = when (it) {
                "Не удалось запустить выбранный движок." -> "dialog_handover_engine_failed"
                "Не удалось повторить подключение." -> "dialog_handover_retry_failed"
                "Подключение отменено." -> "dialog_handover_cancelled"
                else -> null
            }
            Text(if (key == null) it else desktopString(key), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun handoverRetryLabel(inProgress: Boolean, automatic: Boolean): String = when {
    inProgress -> desktopString("dialog_handover_connecting")
    automatic -> desktopString("dialog_handover_disconnect")
    else -> desktopString("dialog_handover_retry")
}

private fun DesktopAppState.retryHandoverPrompt(
    prompt: DesktopRouteConflictPrompt,
    automatic: Boolean,
    attempt: HandoverDialogAttempt,
) {
    // A second click can be queued before Compose disables the buttons.
    if (!attempt.gate.begin(handoverPrompt === prompt && !handoverRetryInProgress)) return
    handoverRetryInProgress = true
    handoverRetryError = null
    val control = DesktopHandoverRetryControl()
    attempt.control = control
    handoverActiveControl = control
    attempt.cancelRequested = false
    // Consent requires both the action shown and the current policy to authorize handover.
    val retry = safeHandoverRetry {
        if (automatic && canAutomaticallyHandover(prompt)) {
            retryDesktopHandover(prompt, control)
        } else {
            retryDesktopManualHandover(prompt, control)
        }
    }
    retry.whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            if (handoverActiveControl === control) handoverActiveControl = null
            if (handoverPrompt !== prompt || attempt.control !== control) return@invokeLater
            attempt.gate.finish()
            attempt.control = null
            handoverRetryInProgress = false
            if (result == DesktopEngineStartOutcome.Started) {
                handoverPrompt = null
                handoverOperaGuard = null
            }
            handoverRetryError = engineStartError(
                result,
                failure,
                fallback = "Не удалось запустить выбранный движок.",
                exceptionFallback = "Не удалось повторить подключение.",
                cancelled = "Подключение отменено.",
            )
        }
    }
}

internal fun safeHandoverRetry(
    start: () -> CompletableFuture<DesktopEngineStartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> = try {
    start()
} catch (failure: Exception) {
    CompletableFuture.failedFuture(failure)
}

private fun DesktopAppState.cancelHandoverPrompt(prompt: DesktopRouteConflictPrompt, attempt: HandoverDialogAttempt) {
    if (handoverPrompt !== prompt || attempt.cancelRequested) return
    val control = attempt.control ?: return
    attempt.cancelRequested = true
    Thread({ control.cancel() }, "ozero-handover-cancel").apply { isDaemon = true }.start()
}

internal fun DesktopAppState.canAutomaticallyHandover(prompt: DesktopRouteConflictPrompt): Boolean =
    prompt.canAutomaticallyHandover &&
        (prompt.handoverManager == DesktopVpnHandoverManager.KARING || identityBoundPolicySupported(prompt.engineId))
