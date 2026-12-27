package ru.ozero.app.ui.settings.engines.singbox

import java.util.ArrayDeque
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode

internal class InsecureSubscriptionRetry(
    private val scope: CoroutineScope,
    private val _uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val retry: suspend (Long) -> Unit,
) {
    private val pendingInsecureRefreshes = ArrayDeque<InsecureRefreshConsent>()
    private val confirmedInsecureRefreshes = ArrayDeque<InsecureRefreshConsent>()
    private val pendingInsecureRefreshLock = Any()
    private val secureRefreshGenerations = mutableMapOf<Long, Long>()
    private var insecureRetryJob: Job? = null

    fun confirm(confirmed: Boolean) {
        val consent = consumePendingInsecureRefresh() ?: return
        if (!confirmed) return
        enqueueConfirmedInsecureRefresh(consent)
    }

    fun beginSecureRefresh(groupId: Long): Long = synchronized(pendingInsecureRefreshLock) {
        val generation = (secureRefreshGenerations[groupId] ?: 0L) + 1L
        secureRefreshGenerations[groupId] = generation
        removeInsecureRefreshGroupLocked(groupId)
        generation
    }

    fun updateInsecureRefreshEligibility(
        group: SubscriptionGroup,
        errorCode: String?,
        generation: Long,
    ) = synchronized(pendingInsecureRefreshLock) {
        if (secureRefreshGenerations[group.id] != generation) return@synchronized
        if (!group.isBuiltin && errorCode == SubscriptionRefreshErrorCode.TLS_CERTIFICATE) {
            enqueuePendingInsecureRefreshLocked(InsecureRefreshConsent(group.id, generation))
        } else {
            removeInsecureRefreshGroupLocked(group.id)
        }
    }

    fun removeInsecureRefreshIfCurrent(groupId: Long, generation: Long) {
        synchronized(pendingInsecureRefreshLock) {
            if (secureRefreshGenerations[groupId] == generation) {
                removeInsecureRefreshGroupLocked(groupId)
            }
        }
    }

    private fun enqueuePendingInsecureRefreshLocked(consent: InsecureRefreshConsent) {
        if (pendingInsecureRefreshes.none { it.groupId == consent.groupId }) {
            pendingInsecureRefreshes.addLast(consent)
        }
        if (_uiState.value.pendingInsecureRefreshGroupId == null) {
            _uiState.update {
                it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
            }
        }
    }

    private fun consumePendingInsecureRefresh(): InsecureRefreshConsent? = synchronized(pendingInsecureRefreshLock) {
        val current = _uiState.value.pendingInsecureRefreshGroupId ?: return@synchronized null
        val consent = pendingInsecureRefreshes.firstOrNull { it.groupId == current }
            ?: return@synchronized null
        pendingInsecureRefreshes.removeFirstOccurrence(consent)
        _uiState.update {
            it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
        }
        consent
    }

    private fun enqueueConfirmedInsecureRefresh(consent: InsecureRefreshConsent) {
        synchronized(pendingInsecureRefreshLock) {
            if (secureRefreshGenerations[consent.groupId] != consent.secureGeneration) return
            if (confirmedInsecureRefreshes.none { it.groupId == consent.groupId }) {
                confirmedInsecureRefreshes.addLast(consent)
            }
            if (insecureRetryJob?.isActive == true) return
            insecureRetryJob = scope.launch {
                while (true) {
                    val nextConsent = pollConfirmedInsecureRefresh() ?: return@launch
                    retry(nextConsent.groupId)
                }
            }
        }
    }

    private fun pollConfirmedInsecureRefresh(): InsecureRefreshConsent? = synchronized(pendingInsecureRefreshLock) {
        while (true) {
            val next = confirmedInsecureRefreshes.pollFirst()
            if (next == null) {
                insecureRetryJob = null
                return@synchronized null
            }
            if (secureRefreshGenerations[next.groupId] == next.secureGeneration) {
                return@synchronized next
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun removeInsecureRefreshGroupLocked(groupId: Long) {
        pendingInsecureRefreshes.firstOrNull { it.groupId == groupId }?.let {
            pendingInsecureRefreshes.removeFirstOccurrence(it)
        }
        confirmedInsecureRefreshes.firstOrNull { it.groupId == groupId }?.let {
            confirmedInsecureRefreshes.removeFirstOccurrence(it)
        }
        if (_uiState.value.pendingInsecureRefreshGroupId == groupId) {
            _uiState.update {
                it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
            }
        }
    }

    fun cancel() {
        insecureRetryJob?.cancel()
        synchronized(pendingInsecureRefreshLock) {
            pendingInsecureRefreshes.clear()
            confirmedInsecureRefreshes.clear()
            _uiState.update { it.copy(pendingInsecureRefreshGroupId = null) }
        }
    }

    private data class InsecureRefreshConsent(
        val groupId: Long,
        val secureGeneration: Long,
    )
}
