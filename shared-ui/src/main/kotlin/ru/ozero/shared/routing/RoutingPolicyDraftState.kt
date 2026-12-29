package ru.ozero.shared.routing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup

class RoutingPolicyDraftState {
    var draft by mutableStateOf<RoutingGroupDraft?>(null)
        private set
    var creating by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var submitted by mutableStateOf<RoutingConfig?>(null)
        private set
    var submittedAfterAttempt by mutableStateOf(0L)
        private set
    var openRequest by mutableStateOf(0)
        private set

    fun open(group: RoutingGroup) {
        if (creating || draft?.original != group) {
            creating = false
            draft = RoutingGroupDraft(group)
            error = null
        }
        openRequest++
    }

    fun create(group: RoutingGroup) {
        creating = true
        draft = RoutingGroupDraft(group)
        error = null
        openRequest++
    }

    fun change(value: RoutingGroupDraft) {
        draft = value
        error = null
    }

    fun cancel() {
        draft = null
        error = null
        creating = false
    }

    fun fail(message: String?) {
        error = message
    }

    fun submit(value: RoutingConfig, writeAttempt: Long) {
        submittedAfterAttempt = writeAttempt
        submitted = value
        error = null
    }

    fun observe(config: RoutingConfig?, saving: Boolean, error: String?, writeAttempt: Long) {
        val pending = submitted ?: return
        if (config == pending) {
            submitted = null
            cancel()
        } else if (writeAttempt > submittedAfterAttempt && !saving && error != null) {
            submitted = null
            this.error = error
        }
    }
}
