package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.GfVpnCyberportalConsentDialog

/** The loading job belongs to Home and is cancelled when Home leaves composition. */
@Composable
internal fun GfVpnHomeConsent(
    visible: Boolean,
    engineId: String?,
    browse: (() -> Unit)?,
    quickStart: (suspend () -> Unit)?,
    russian: Boolean,
    onDismiss: () -> Unit,
) {
    var quickRunning by remember { mutableStateOf(false) }
    var quickJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(engineId) {
        if (engineId != DesktopEngineOption.GFVPN.name) {
            quickJob?.cancel()
            onDismiss()
        }
    }
    if (visible && (browse != null || quickRunning)) {
        GfVpnCyberportalConsentDialog(
            russian = russian,
            loading = quickRunning,
            onDismiss = {
                quickJob?.cancel()
                onDismiss()
            },
            onConfirm = {
                onDismiss()
                browse?.invoke()
            },
            onQuickStart = quickStart?.let { start ->
                {
                    if (!quickRunning) {
                        quickRunning = true
                        quickJob = scope.launch {
                            try {
                                start()
                            } finally {
                                quickRunning = false
                                onDismiss()
                                quickJob = null
                            }
                        }
                    }
                }
            } ?: if (quickRunning) ({}) else null,
        )
    }
}
