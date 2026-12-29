package ru.ozero.shared.routing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import ru.ozero.shared.routingui.RoutingConfig

data class RoutingPolicyPresetLabels(
    val russia: String,
    val full: String,
    val title: String,
    val russiaDetail: String,
    val fullDetail: String,
    val confirm: String,
    val cancel: String,
    val changed: String,
)

@Composable
fun RoutingPolicyPresets(
    config: RoutingConfig?,
    enabled: Boolean,
    russiaEnabled: Boolean,
    rejectChanged: Boolean,
    labels: RoutingPolicyPresetLabels,
    onApply: (Boolean) -> String?,
    visible: Boolean = true,
    dismissWhenDisabled: Boolean = false,
    afterButtons: @Composable () -> Unit = {},
) {
    val state = remember { RoutingPolicyPresetState() }
    if (visible && config != null) {
        RoutingPresetButtons(
            russiaLabel = labels.russia,
            fullLabel = labels.full,
            russiaEnabled = enabled && russiaEnabled,
            fullEnabled = enabled,
            onRussia = { state.request(true, config) },
            onFull = { state.request(false, config) },
        )
    }
    if (visible && config != null) afterButtons()
    state.pending?.let { pending ->
        RoutingPresetDialog(
            title = labels.title,
            description = if (pending.russia) labels.russiaDetail else labels.fullDetail,
            confirm = labels.confirm,
            cancel = labels.cancel,
            onDismiss = state::dismiss,
            onConfirm = {
                if (config == null) {
                    state.dismiss()
                } else if (!enabled && dismissWhenDisabled) {
                    state.dismiss()
                } else {
                    state.confirm(config, rejectChanged, labels.changed, onApply)
                }
            },
            error = state.error,
        )
    }
}
