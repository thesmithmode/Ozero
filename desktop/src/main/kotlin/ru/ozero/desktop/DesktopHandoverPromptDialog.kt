package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle

internal class DesktopHandoverRetryGate {
    private val retrying = AtomicBoolean(false)

    fun begin(isCurrentPrompt: Boolean): Boolean = isCurrentPrompt && retrying.compareAndSet(false, true)

    fun finish() {
        retrying.set(false)
    }
}

@Composable
internal fun DesktopAppState.HandoverPromptDialog() {
    handoverPrompt?.let { prompt ->
        val retryGate = remember(prompt) { DesktopHandoverRetryGate() }
        // A second click can be queued before Compose disables the buttons.
        fun canRespond() = handoverPrompt == prompt && !handoverRetryInProgress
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
                    Text(desktopRouteConflictInstructions(prompt))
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
                        val retry = if (prompt.canAutomaticallyHandover) {
                            retryDesktopHandover(prompt)
                        } else {
                            retryDesktopManualHandover(prompt)
                        }
                        retry.whenComplete { result, failure ->
                            SwingUtilities.invokeLater {
                                if (handoverPrompt != prompt) return@invokeLater
                                retryGate.finish()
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
                            prompt.canAutomaticallyHandover -> "Отключить и продолжить"
                            else -> "Повторить"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !handoverRetryInProgress,
                    onClick = ::dismiss,
                ) { Text("Оставить как есть") }
            },
        )
    }
}
