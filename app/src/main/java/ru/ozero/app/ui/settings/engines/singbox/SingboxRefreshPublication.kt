package ru.ozero.app.ui.settings.engines.singbox

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup

internal class SingboxRefreshPublication(
    private val uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val profileLimit: Int,
) {
    private val owners = SingboxRefreshOwnership { groupId ->
        uiState.update { it.copy(isRefreshing = it.isRefreshing - groupId) }
    }

    class Refresh(val group: SubscriptionGroup, val owner: Any)

    suspend fun begin(groupId: Long): Refresh? {
        val owner = owners.begin(groupId)
        var started = false
        try {
            val group = groupDao.getById(groupId) ?: return null
            currentCoroutineContext().ensureActive()
            if (!group.hasRefreshSource || !owners.owns(groupId, owner)) return null
            uiState.update {
                it.copy(
                    isRefreshing = it.isRefreshing + groupId,
                    groupRefreshErrors = it.groupRefreshErrors - groupId,
                )
            }
            started = true
            return Refresh(group, owner)
        } finally {
            if (!started) owners.finish(groupId, owner)
        }
    }

    suspend fun resultReady(groupId: Long, owner: Any): Boolean {
        currentCoroutineContext().ensureActive()
        if (!owners.owns(groupId, owner)) return false
        owners.resultReady(groupId, owner)
        return true
    }

    suspend fun finish(groupId: Long, owner: Any, errorMsg: String?) {
        try {
            if (owners.owns(groupId, owner)) publish(groupId, owner, errorMsg)
        } finally {
            owners.finish(groupId, owner)
        }
    }

    fun forget(groupId: Long) {
        owners.forget(groupId)
        uiState.update {
            it.copy(
                groupProfiles = it.groupProfiles - groupId,
                groupRefreshErrors = it.groupRefreshErrors - groupId,
            )
        }
    }

    fun cancelAll() {
        owners.cancelAll()
        uiState.update { it.copy(isRefreshing = emptySet()) }
    }

    private suspend fun publish(groupId: Long, owner: Any, errorMsg: String?) {
        currentCoroutineContext().ensureActive()
        val visibleProfiles = profileDao.getByGroupIdLimited(groupId, profileLimit)
        currentCoroutineContext().ensureActive()
        if (!owners.claimPublication(groupId, owner)) return
        uiState.update {
            it.copy(
                groupProfiles = it.groupProfiles + (groupId to visibleProfiles),
                groupRefreshErrors = if (errorMsg != null) {
                    it.groupRefreshErrors + (groupId to errorMsg)
                } else {
                    it.groupRefreshErrors - groupId
                },
            )
        }
    }
}
