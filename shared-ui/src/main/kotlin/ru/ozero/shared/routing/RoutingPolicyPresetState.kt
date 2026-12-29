package ru.ozero.shared.routing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ru.ozero.shared.routingui.RoutingConfig

data class PendingRoutingPreset(val russia: Boolean, val original: RoutingConfig)

class RoutingPolicyPresetState {
    var pending by mutableStateOf<PendingRoutingPreset?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun request(russia: Boolean, config: RoutingConfig) {
        pending = PendingRoutingPreset(russia, config)
        error = null
    }

    fun dismiss() {
        pending = null
        error = null
    }

    fun confirm(
        current: RoutingConfig,
        rejectChanged: Boolean,
        changedMessage: String,
        apply: (Boolean) -> String?,
    ): Boolean {
        val selected = pending ?: return false
        error = if (rejectChanged && current != selected.original) changedMessage else apply(selected.russia)
        if (error != null) return false
        dismiss()
        return true
    }
}
