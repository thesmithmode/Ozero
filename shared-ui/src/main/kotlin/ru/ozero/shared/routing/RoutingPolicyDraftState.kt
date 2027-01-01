package ru.ozero.shared.routing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup

sealed interface RoutingDraftFeedback {
    data class Label(val key: String) : RoutingDraftFeedback
    data class Message(val value: String) : RoutingDraftFeedback
}

class RoutingPolicyDraftState {
    var draft by mutableStateOf<RoutingGroupDraft?>(null)
        private set
    var creating by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<RoutingDraftFeedback?>(null)
        private set
    var submitted by mutableStateOf<RoutingConfig?>(null)
        private set
    var submittedAfterAttempt by mutableStateOf(0L)
        private set
    private var editedAfterSubmit = false
    var openRequest by mutableStateOf(0)
        private set

    fun open(group: RoutingGroup) {
        if (creating || draft?.original != group) {
            submitted = null
            creating = false
            draft = RoutingGroupDraft(group)
            feedback = null
        }
        openRequest++
    }

    fun create(group: RoutingGroup) {
        submitted = null
        creating = true
        draft = RoutingGroupDraft(group)
        feedback = null
        openRequest++
    }

    fun change(value: RoutingGroupDraft) {
        if (submitted != null && value != draft) editedAfterSubmit = true
        draft = value
        feedback = null
    }

    fun cancel() {
        submitted = null
        draft = null
        feedback = null
        creating = false
    }

    fun fail(value: RoutingDraftFeedback?) {
        feedback = value
    }

    fun submit(value: RoutingConfig, writeAttempt: Long) {
        editedAfterSubmit = false
        submittedAfterAttempt = writeAttempt
        submitted = value
        feedback = null
    }

    fun observe(config: RoutingConfig?, saving: Boolean, error: String?, writeAttempt: Long) {
        val pending = submitted ?: return
        val ownedAttempt = submittedAfterAttempt + 1
        if (writeAttempt > ownedAttempt) {
            submitted = null
            return
        }
        if (saving) return
        if (writeAttempt == ownedAttempt && error != null) {
            submitted = null
            feedback = RoutingDraftFeedback.Message(error)
        } else if (config == pending) {
            confirm(pending)
        }
    }

    private fun confirm(config: RoutingConfig) {
        submitted = null
        val current = draft
        if (!editedAfterSubmit || current == null) {
            cancel()
            return
        }
        val saved = config.groups.firstOrNull { it.id == current.original.id } ?: return
        draft = current.copy(original = saved)
        creating = false
    }
}
