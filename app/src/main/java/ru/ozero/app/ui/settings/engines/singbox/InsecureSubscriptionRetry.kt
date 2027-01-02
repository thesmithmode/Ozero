package ru.ozero.app.ui.settings.engines.singbox

import java.util.ArrayDeque
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode

internal class InsecureSubscriptionRetry(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val retry: suspend (Long) -> Unit,
) {
    private val pendingInsecureRefreshes = ArrayDeque<InsecureRefreshConsent>()
    private val confirmedInsecureRefreshes = ArrayDeque<InsecureRefreshConsent>()
    private val pendingInsecureRefreshLock = Any()
    private var nextGeneration = 0L
    private val secureRefreshes = mutableMapOf<Long, SecureRefresh>()
    private var insecureRetryJob: Job? = null

    fun confirm(confirmed: Boolean) {
        val consent = consumePendingInsecureRefresh() ?: return
        if (!confirmed) return
        enqueueConfirmedInsecureRefresh(consent)
    }

    fun beginSecureRefresh(groupId: Long): Long = synchronized(pendingInsecureRefreshLock) {
        nextGeneration += 1L
        val generation = nextGeneration
        secureRefreshes.put(groupId, SecureRefresh(generation))?.activeRetry?.cancel()
        removeInsecureRefreshGroupLocked(groupId)
        generation
    }

    fun recordSecureResult(groupId: Long, generation: Long): Long? = synchronized(pendingInsecureRefreshLock) {
        val current = secureRefreshes[groupId] ?: return@synchronized null
        if (current.generation == generation) {
            current.received = true
            generation
        } else if (current.received) {
            // A waiter can run a new flight after a newer request completed. Never reuse an old consent.
            val resultGeneration = beginSecureRefresh(groupId)
            secureRefreshes.getValue(groupId).received = true
            resultGeneration
        } else {
            null
        }
    }

    fun forgetGroup(groupId: Long) {
        synchronized(pendingInsecureRefreshLock) {
            secureRefreshes.remove(groupId)?.activeRetry?.cancel()
            removeInsecureRefreshGroupLocked(groupId)
        }
    }

    fun updateInsecureRefreshEligibility(
        group: SubscriptionGroup,
        errorCode: String?,
        generation: Long,
    ) = synchronized(pendingInsecureRefreshLock) {
        if (secureRefreshes[group.id]?.generation != generation) return@synchronized
        if (!group.isBuiltin && errorCode == SubscriptionRefreshErrorCode.TLS_CERTIFICATE) {
            enqueuePendingInsecureRefreshLocked(InsecureRefreshConsent(group.id, generation))
        } else {
            removeInsecureRefreshGroupLocked(group.id)
        }
    }

    fun removeInsecureRefreshIfCurrent(groupId: Long, generation: Long) {
        synchronized(pendingInsecureRefreshLock) {
            if (secureRefreshes[groupId]?.generation == generation) {
                removeInsecureRefreshGroupLocked(groupId)
            }
        }
    }

    private fun enqueuePendingInsecureRefreshLocked(consent: InsecureRefreshConsent) {
        if (pendingInsecureRefreshes.none { it.groupId == consent.groupId }) {
            pendingInsecureRefreshes.addLast(consent)
        }
        if (uiState.value.pendingInsecureRefreshGroupId == null) {
            uiState.update {
                it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
            }
        }
    }

    private fun consumePendingInsecureRefresh(): InsecureRefreshConsent? = synchronized(pendingInsecureRefreshLock) {
        val current = uiState.value.pendingInsecureRefreshGroupId ?: return@synchronized null
        val consent = pendingInsecureRefreshes.firstOrNull { it.groupId == current }
            ?: return@synchronized null
        pendingInsecureRefreshes.removeFirstOccurrence(consent)
        uiState.update {
            it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
        }
        consent
    }

    private fun enqueueConfirmedInsecureRefresh(consent: InsecureRefreshConsent) {
        synchronized(pendingInsecureRefreshLock) {
            if (secureRefreshes[consent.groupId]?.generation != consent.secureGeneration) return
            if (confirmedInsecureRefreshes.none { it.groupId == consent.groupId }) {
                confirmedInsecureRefreshes.addLast(consent)
            }
            if (insecureRetryJob?.isActive == true) return
            insecureRetryJob = scope.launch {
                while (true) {
                    val nextRetry = pollConfirmedInsecureRefresh() ?: return@launch
                    nextRetry.join()
                }
            }
        }
    }

    private fun CoroutineScope.pollConfirmedInsecureRefresh(): Job? = synchronized(pendingInsecureRefreshLock) {
        while (true) {
            val next = confirmedInsecureRefreshes.pollFirst()
            if (next == null) {
                insecureRetryJob = null
                return@synchronized null
            }
            val refresh = secureRefreshes[next.groupId] ?: continue
            if (refresh.generation == next.secureGeneration) {
                // Attach before starting so a secure refresh can revoke even a suspended retry.
                val job = launch(start = CoroutineStart.LAZY) { retry(next.groupId) }
                refresh.activeRetry = job
                return@synchronized job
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
        if (uiState.value.pendingInsecureRefreshGroupId == groupId) {
            uiState.update {
                it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
            }
        }
    }

    fun cancel() {
        insecureRetryJob?.cancel()
        synchronized(pendingInsecureRefreshLock) {
            secureRefreshes.clear()
            pendingInsecureRefreshes.clear()
            confirmedInsecureRefreshes.clear()
            uiState.update { it.copy(pendingInsecureRefreshGroupId = null) }
        }
    }

    private class SecureRefresh(val generation: Long) {
        var received = false
        var activeRetry: Job? = null
    }

    private data class InsecureRefreshConsent(
        val groupId: Long,
        val secureGeneration: Long,
    )
}
