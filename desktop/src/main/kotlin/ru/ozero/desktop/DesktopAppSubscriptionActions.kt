package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.ALL_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.AUTO_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.dueDesktopSubscriptions
import ru.ozero.desktop.settings.refreshDesktopSubscriptionBatch
import ru.ozero.desktop.settings.removeDesktopSubscriptionGroup
import ru.ozero.desktop.settings.updateDesktopSubscriptionSource
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal val DesktopAppState.saveSingboxProfileSelection get() = {
    val selectedProfileId = profileId
    if (selectedProfileId != null) {
        val selectedProfile = profile
        val localProfile = selectedProfile?.takeIf { it.desktopSelectionId() == selectedProfileId }
        val updatedPreferences = userPreferences.copy(
            lastEngineId = SINGBOX_ENGINE_ID,
            selectedServerId = selectedProfileId,
        )
        persistSingboxSelection(updatedPreferences, localProfile)
    }
}

internal val DesktopAppState.hasSelectedSingboxSubscription: Boolean
    get() = userPreferences.selectedServerId?.takeIf { it.startsWith(SINGBOX_PROFILE_ID_PREFIX) }
        ?.removePrefix(SINGBOX_PROFILE_ID_PREFIX)?.let { !it.isLocalSingboxFingerprint() } == true

internal fun DesktopAppState.canPreviewSavedSingbox(candidate: SingboxDesktopProfile): Boolean {
    val selected = userPreferences.selectedServerId ?: return true
    return !selected.startsWith(SINGBOX_PROFILE_ID_PREFIX) || selected == candidate.desktopSelectionId()
}

internal fun DesktopAppState.saveSavedSingboxPreview(preview: SingboxDesktopProfile) {
    if (profile != null || !canPreviewSavedSingbox(preview)) {
        profileSaveError = "Выбор профиля изменился. Выберите профиль заново."
        return
    }
    val stillSaved = runCatching { singboxProfileStore.load()?.sourceJson == preview.sourceJson }
        .getOrDefault(false)
    if (!stillSaved) {
        profileSaveError = "Сохранённый локальный профиль изменился или недоступен."
        return
    }
    val preferences = userPreferences.copy(
        lastEngineId = SINGBOX_ENGINE_ID,
        selectedServerId = preview.desktopSelectionId(),
    )
    if (persistSingboxSelection(preferences, preview)) profile = preview
}

private fun DesktopAppState.persistSingboxSelection(
    preferences: DesktopUserPreferences,
    localProfile: SingboxDesktopProfile?,
): Boolean = try {
    val previousProfile = singboxProfileStore.snapshot()
    try {
        singboxProfileStore.save(localProfile)
        preferencesStore.save(preferences)
    } catch (failure: Exception) {
        try {
            singboxProfileStore.restore(previousProfile)
        } catch (rollbackFailure: Exception) {
            failure.addSuppressed(rollbackFailure)
        }
        throw failure
    } finally {
        previousProfile?.fill(0)
    }
    userPreferences = preferences
    profileSaveError = null
    true
} catch (failure: Exception) {
    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save sing-box selection", failure)
    profileSaveError = "Не удалось сохранить выбор профиля в настройках ПК."
    false
}

internal val DesktopAppState.setSubscriptionProfileSortByName: (Boolean) -> Unit get() = { enabled ->
    val updatedPreferences = userPreferences.copy(singboxSortByName = enabled)
    runCatching { preferencesStore.save(updatedPreferences) }
        .onSuccess {
            userPreferences = updatedPreferences
            profileSaveError = null
        }
        .onFailure { profileSaveError = "Не удалось сохранить порядок серверов sing-box." }
}

internal val DesktopAppState.refreshSubscription: (String, Boolean?) -> Unit get() = refresh@{ id, allowInsecureTls ->
    if (desktopBackupRestoring || refreshingSubscriptionId != null) return@refresh
    val existingGroup = subscriptionGroups.firstOrNull { it.id == id } ?: return@refresh
    val group = allowInsecureTls?.let { existingGroup.copy(allowInsecureTls = it) } ?: existingGroup
    refreshingSubscriptionId = id
    subscriptionError = null
    coroutineScope.launch {
        try {
            val attemptedAt = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(subscriptionClient.refresh(group, attemptedAt))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
            val updatedGroup = result.getOrElse { failure ->
                val errorCode = (failure as? DesktopSubscriptionRefreshException)?.errorCode ?: "unknown"
                subscriptionError = failure.message ?: "Не удалось обновить подписку."
                group.copy(lastAttemptAt = attemptedAt, lastRefreshErrorCode = errorCode)
            }
            val updatedGroups = subscriptionGroups.map { current ->
                if (current.id ==
                    id
                ) {
                    updatedGroup
                } else {
                    current
                }
            }
            val persisted = withContext(Dispatchers.IO) { runCatching { subscriptionStore.save(updatedGroups) } }
            if (persisted.isSuccess) {
                val latestPreferences = withContext(Dispatchers.IO) {
                    runCatching { preferencesStore.load() }.getOrDefault(userPreferences)
                }
                val selectedId = latestPreferences.selectedSingboxSubscriptionId()
                if (selectedId != null &&
                    group.profiles.any { it.id == selectedId } &&
                    updatedGroup.profiles.none { it.id == selectedId }
                ) {
                    profile = null
                    val updatedPreferences = latestPreferences.copy(selectedServerId = null)
                    runCatching { preferencesStore.save(updatedPreferences) }
                        .onSuccess { userPreferences = updatedPreferences }
                        .onFailure { profileSaveError = "Обновите выбор sing-box: сервер из подписки изменился." }
                }
                subscriptionGroups = updatedGroups
            } else {
                subscriptionError = "Не удалось безопасно сохранить обновлённую подписку."
            }
        } finally {
            if (refreshingSubscriptionId == id) refreshingSubscriptionId = null
        }
    }
}

internal val DesktopAppState.refreshSubscriptionBatch:
    (List<DesktopSubscriptionGroup>, String) -> Unit get() = refreshBatch@{
            requested,
            busyId
        ->
        if (desktopBackupRestoring || refreshingSubscriptionId != null || requested.isEmpty()) return@refreshBatch
        val groupsToRefresh = requested
        refreshingSubscriptionId = busyId
        subscriptionError = null
        coroutineScope.launch {
            try {
                val attemptedAt = System.currentTimeMillis()
                val refreshedGroups = withContext(Dispatchers.IO) {
                    refreshDesktopSubscriptionBatch(groupsToRefresh, attemptedAt) { group, timestamp ->
                        subscriptionClient.refresh(group, timestamp)
                    }
                }
                val refreshedById = refreshedGroups.associateBy(DesktopSubscriptionGroup::id)
                val updatedGroups = subscriptionGroups.map { refreshedById[it.id] ?: it }
                val failedCount = refreshedGroups.count {
                    it.lastAttemptAt == attemptedAt && it.lastRefreshErrorCode != null
                }
                val persisted = withContext(Dispatchers.IO) { runCatching { subscriptionStore.save(updatedGroups) } }
                if (persisted.isSuccess) {
                    if (failedCount > 0) {
                        subscriptionError = if (busyId == AUTO_SUBSCRIPTIONS_REFRESH_ID) {
                            "Не удалось автоматически обновить подписок: $failedCount из ${groupsToRefresh.size}."
                        } else {
                            "Не удалось обновить подписок: $failedCount из ${groupsToRefresh.size}."
                        }
                    }
                    val latestPreferences = withContext(Dispatchers.IO) {
                        runCatching { preferencesStore.load() }.getOrDefault(userPreferences)
                    }
                    val selectedId = latestPreferences.selectedSingboxSubscriptionId()
                    val selectedWasRefreshed = selectedId != null &&
                        groupsToRefresh.any { old ->
                            old.profiles.any { it.id == selectedId }
                        }
                    val selectedStillExists = selectedId != null &&
                        updatedGroups.any { current ->
                            current.profiles.any { it.id == selectedId }
                        }
                    if (selectedWasRefreshed && !selectedStillExists) {
                        profile = null
                        val updatedPreferences = latestPreferences.copy(selectedServerId = null)
                        runCatching { preferencesStore.save(updatedPreferences) }
                            .onSuccess { userPreferences = updatedPreferences }
                            .onFailure { profileSaveError = "Обновите выбор sing-box: сервер из подписки изменился." }
                    }
                    subscriptionGroups = updatedGroups
                } else {
                    subscriptionError = "Не удалось безопасно сохранить обновлённые подписки."
                }
            } finally {
                if (refreshingSubscriptionId == busyId) refreshingSubscriptionId = null
            }
        }
    }

internal val DesktopAppState.refreshAllSubscriptions: () -> Unit get() = {
    refreshSubscriptionBatch(subscriptionGroups, ALL_SUBSCRIPTIONS_REFRESH_ID)
}

internal val DesktopAppState.refreshDueSubscriptions: () -> Unit get() = {
    refreshSubscriptionBatch(
        dueDesktopSubscriptions(subscriptionGroups, System.currentTimeMillis()),
        AUTO_SUBSCRIPTIONS_REFRESH_ID,
    )
}

internal val DesktopAppState.addSubscription: (String, String) -> Unit get() = add@{ name, url ->
    if (refreshingSubscriptionId != null) return@add
    val group = DesktopSubscriptionGroup(
        id = DesktopSubscriptionStore.newGroupId(),
        name = name.trim(),
        url = url.trim(),
        userOrder = subscriptionGroups.size,
    )
    val updatedGroups = subscriptionGroups + group
    val saved = runCatching { subscriptionStore.save(updatedGroups) }
    if (saved.isFailure) {
        subscriptionError = saved.exceptionOrNull()?.message ?: "Не удалось сохранить подписку."
    } else {
        subscriptionGroups = updatedGroups
        subscriptionError = null
        refreshSubscription(group.id, null)
    }
}

internal val DesktopAppState.editSubscription: (String, String, String) -> Unit get() = { id, name, url ->
    if (refreshingSubscriptionId == null) {
        val group = subscriptionGroups.firstOrNull { it.id == id }
        val updated = updateDesktopSubscriptionSource(subscriptionGroups, id, name, url)
        if (group != null && updated != null) {
            val sourceChanged = group.url != updated.url
            val updatedGroups = subscriptionGroups.map { if (it.id == id) updated else it }
            runCatching { subscriptionStore.save(updatedGroups) }
                .onSuccess {
                    subscriptionGroups = updatedGroups
                    subscriptionError = null
                    if (sourceChanged &&
                        selectedSubscriptionProfileId != null &&
                        group.profiles.any { it.id == selectedSubscriptionProfileId }
                    ) {
                        profile = null
                        val updatedPreferences = userPreferences.copy(selectedServerId = null)
                        runCatching { preferencesStore.save(updatedPreferences) }
                            .onSuccess { userPreferences = updatedPreferences }
                            .onFailure { profileSaveError = "Не удалось сбросить выбор изменённой подписки." }
                    }
                    if (sourceChanged) refreshSubscription(id, null)
                }
                .onFailure { subscriptionError = "Не удалось сохранить подписку. Проверьте название и URL." }
        }
    }
}

internal val DesktopAppState.removeSubscription: (String) -> Unit get() = { id ->
    val group = subscriptionGroups.firstOrNull { it.id == id }
    if (group != null && refreshingSubscriptionId == null) {
        val updatedGroups = removeDesktopSubscriptionGroup(subscriptionGroups, id)
        runCatching { subscriptionStore.save(updatedGroups) }
            .onSuccess {
                subscriptionGroups = updatedGroups
                val removedProfileIds = group.profiles.map(DesktopSubscriptionProfile::id).toSet()
                val selectedProfileRemoved = selectedSubscriptionProfileId != null &&
                    selectedSubscriptionProfileId in removedProfileIds
                val updatedPreferences = userPreferences.copy(
                    lastEngineId = userPreferences.lastEngineId,
                    selectedServerId = if (selectedProfileRemoved) null else userPreferences.selectedServerId,
                    singboxChainProfileIds = userPreferences.singboxChainProfileIds.filterNot {
                        it in
                            removedProfileIds
                    },
                )
                if (updatedPreferences != userPreferences) {
                    runCatching { preferencesStore.save(updatedPreferences) }
                        .onSuccess {
                            userPreferences = updatedPreferences
                            if (selectedProfileRemoved) profile = null
                        }
                        .onFailure {
                            profileSaveError = "Не удалось очистить удалённые профили из цепочки sing-box."
                        }
                }
                subscriptionError = null
            }
            .onFailure { subscriptionError = "Не удалось удалить подписку." }
    }
}

internal val DesktopAppState.moveSubscription: (String, Int) -> Unit get() = { id, offset ->
    val ordered = subscriptionGroups.sortedBy(DesktopSubscriptionGroup::userOrder).toMutableList()
    val from = ordered.indexOfFirst { it.id == id }
    val to = from + offset
    if (from >= 0 && to in ordered.indices) {
        val moved = ordered.removeAt(from)
        ordered.add(to, moved)
        val updatedGroups = ordered.mapIndexed { index, group -> group.copy(userOrder = index) }
        runCatching { subscriptionStore.save(updatedGroups) }
            .onSuccess { subscriptionGroups = updatedGroups }
            .onFailure { subscriptionError = "Не удалось изменить порядок подписок." }
    }
}

internal val DesktopAppState.allowInsecureTlsRetry: (String) -> Unit get() = { id ->
    val group = subscriptionGroups.firstOrNull { it.id == id }
    if (group != null) {
        val updatedGroups = subscriptionGroups.map {
            if (it.id == id) it.copy(allowInsecureTls = true) else it
        }
        runCatching { subscriptionStore.save(updatedGroups) }
            .onSuccess {
                subscriptionGroups = updatedGroups
                refreshSubscription(id, true)
            }
            .onFailure { subscriptionError = "Не удалось сохранить настройку TLS." }
    }
}

internal val DesktopAppState.disableInsecureTls: (String) -> Unit get() = { id ->
    val updatedGroups = subscriptionGroups.map {
        if (it.id == id) it.copy(allowInsecureTls = false) else it
    }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess { subscriptionGroups = updatedGroups }
        .onFailure { subscriptionError = "Не удалось включить проверку TLS." }
}

internal val DesktopAppState.toggleSubscriptionAutoUpdate: (String, Boolean) -> Unit get() = { id, enabled ->
    val updatedGroups = subscriptionGroups.map { if (it.id == id) it.copy(autoUpdate = enabled) else it }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess { subscriptionGroups = updatedGroups }
        .onFailure { subscriptionError = "Не удалось сохранить Auto-обновление подписки." }
}

internal val DesktopAppState.selectSubscriptionProfile: (DesktopSubscriptionProfile) -> Unit get() = { selected ->
    if (connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        !connectionSnapshot.operationPending &&
        !connectionSnapshot.disconnecting
    ) {
        runCatching { SingboxDesktopProfile.parse(selected.profileJson) }
            .onSuccess { selectedProfile ->
                val updatedPreferences = userPreferences.copy(
                    lastEngineId = SINGBOX_ENGINE_ID,
                    selectedServerId = SINGBOX_PROFILE_ID_PREFIX + selected.id,
                    singboxChainProfileIds = userPreferences.singboxChainProfileIds.filterNot { it == selected.id },
                )
                if (persistSingboxSelection(updatedPreferences, null)) {
                    profile = selectedProfile
                    singboxImportError = null
                }
            }
            .onFailure { subscriptionError = "Этот сервер подписки не поддерживается desktop." }
    } else {
        subscriptionError = "Отключите sing-box перед сменой сервера подписки."
    }
}
