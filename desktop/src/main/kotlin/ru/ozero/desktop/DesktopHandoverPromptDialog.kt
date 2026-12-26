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
import javax.swing.SwingUtilities
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle

@Composable
internal fun DesktopAppState.HandoverPromptDialog() {
    handoverPrompt?.let { prompt ->
        val retryGate = remember(prompt) { DesktopHandoverRetryGate() }
        var retryControl by remember(prompt) { mutableStateOf<DesktopHandoverRetryControl?>(null) }
        var cancelRequested by remember(prompt) { mutableStateOf(false) }
        val automaticHandover = canAutomaticallyHandover(prompt)

        // A second click can be queued before Compose disables the buttons.
        fun canRespond() = handoverPrompt === prompt && !handoverRetryInProgress
        fun dismiss() {
            if (canRespond()) handoverPrompt = null
        }
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = {
                Text(desktopRouteConflictTitle(prompt))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(desktopRouteConflictInstructions(prompt, automaticHandover))
                    handoverRetryError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !handoverRetryInProgress,
                    onClick = {
                        if (!retryGate.begin(canRespond())) return@Button
                        handoverRetryInProgress = true
                        handoverRetryError = null
                        val control = DesktopHandoverRetryControl()
                        retryControl = control
                        cancelRequested = false
                        // Consent requires both the action shown to the user and
                        // the current policy to authorize automatic handover.
                        val retry = if (automaticHandover && canAutomaticallyHandover(prompt)) {
                            retryDesktopHandover(prompt, control)
                        } else {
                            retryDesktopManualHandover(prompt, control)
                        }
                        retry.whenComplete { result, failure ->
                            SwingUtilities.invokeLater {
                                if (handoverPrompt !== prompt || retryControl !== control) return@invokeLater
                                retryGate.finish()
                                retryControl = null
                                handoverRetryInProgress = false
                                if (result == DesktopEngineStartOutcome.Started) handoverPrompt = null
                                handoverRetryError = engineStartError(
                                    result,
                                    failure,
                                    fallback = "Не удалось запустить выбранный движок.",
                                    exceptionFallback = "Не удалось повторить подключение.",
                                    cancelled = "Подключение отменено.",
                                )
                            }
                        }
                    },
                ) {
                    Text(
                        when {
                            handoverRetryInProgress -> "Подключение…"
                            automaticHandover -> "Отключить и продолжить"
                            else -> "Повторить"
                        },
                    )
                }
            },
            dismissButton = {
                if (handoverRetryInProgress) {
                    TextButton(
                        enabled = !cancelRequested && retryControl != null,
                        onClick = {
                            if (handoverPrompt !== prompt || cancelRequested) return@TextButton
                            val control = retryControl ?: return@TextButton
                            cancelRequested = true
                            Thread({ control.cancel() }, "ozero-handover-cancel").apply { isDaemon = true }.start()
                        },
                    ) { Text(if (cancelRequested) "Отмена…" else "Отменить подключение") }
                } else {
                    TextButton(onClick = ::dismiss) { Text("Оставить как есть") }
                }
            },
        )
    }
}

internal fun DesktopAppState.canAutomaticallyHandover(prompt: DesktopRouteConflictPrompt): Boolean =
    prompt.canAutomaticallyHandover &&
        (prompt.handoverManager == DesktopVpnHandoverManager.KARING || identityBoundPolicySupported(prompt.engineId))
