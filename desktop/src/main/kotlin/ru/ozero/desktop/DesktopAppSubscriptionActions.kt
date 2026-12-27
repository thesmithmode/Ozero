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
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSingboxShareImportException
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.MAX_SINGBOX_CHAIN_PROFILES
import ru.ozero.desktop.settings.capSubscriptionProfiles
import ru.ozero.desktop.settings.dueDesktopSubscriptions
import ru.ozero.desktop.settings.fitDesktopSubscriptionRefreshes
import ru.ozero.desktop.settings.importDesktopManualSingboxGroup
import ru.ozero.desktop.settings.isSupportedSubscriptionUrl
import ru.ozero.desktop.settings.refreshDesktopSubscriptionBatch
import ru.ozero.desktop.settings.removeDesktopSubscriptionGroup
import ru.ozero.desktop.settings.updateDesktopSubscriptionSource
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun DesktopAppState.singboxProfileChangeBlocked(cachedSelection: Boolean = false): Boolean {
    val blocked = if (cachedSelection) {
        cachedSingboxSelectionBlocked(includeLive = true)
    } else {
        desktopBackupRestoring || backupImportBlocked
    }
    if (!blocked) return false
    profileSaveError = "Дождитесь завершения операции и отключите VPN перед сменой профиля sing-box."
    return true
}

internal val DesktopAppState.saveSingboxProfileSelection: () -> Unit get() = save@{
    val selectedProfileId = profileId
    if (selectedProfileId != null) {
        if (singboxProfileChangeBlocked()) return@save
        val selectedProfile = profile
        val localProfile = selectedProfile?.takeIf { it.desktopSelectionId() == selectedProfileId }
        val updatedPreferences = userPreferences.copy(
            singboxSelectionId = selectedProfileId,
            singboxAutoSelect = false,
            singboxPinnedProfileId = null,
        )
        persistSingboxSelection(updatedPreferences, localProfile)
    }
}

internal val DesktopAppState.hasSelectedSingboxSubscription: Boolean
    get() = userPreferences.singboxAutoSelect ||
        userPreferences.singboxSelectionId?.takeIf { it.startsWith(SINGBOX_PROFILE_ID_PREFIX) }
            ?.removePrefix(SINGBOX_PROFILE_ID_PREFIX)?.let { !it.isLocalSingboxFingerprint() } == true

internal fun DesktopAppState.canPreviewSavedSingbox(candidate: SingboxDesktopProfile): Boolean {
    if (userPreferences.singboxAutoSelect) return false
    val selected = userPreferences.singboxSelectionId ?: return true
    return !selected.startsWith(SINGBOX_PROFILE_ID_PREFIX) || selected == candidate.desktopSelectionId()
}

internal fun DesktopAppState.saveSavedSingboxPreview(preview: SingboxDesktopProfile) {
    if (singboxProfileChangeBlocked()) return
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
        singboxSelectionId = preview.desktopSelectionId(),
        singboxAutoSelect = false,
        singboxPinnedProfileId = null,
    )
    if (persistSingboxSelection(preferences, preview)) profile = preview
}

private fun DesktopAppState.persistSingboxSelection(
    preferences: DesktopUserPreferences,
    localProfile: SingboxDesktopProfile?,
): Boolean = try {
    persistDesktopSingboxSelection(singboxProfileStore, preferencesStore, localProfile) {
        preferencesStore.save(preferences)
    }
    persistedLocalSingboxProfile = localProfile
    userPreferences = preferences
    profileSaveError = null
    true
} catch (failure: DesktopBackupRollbackException) {
    desktopBackupRecoveryRequired = true
    desktopBackupRestoring = true
    singboxSelectionFailed(failure)
} catch (failure: Exception) {
    singboxSelectionFailed(failure)
}

private fun DesktopAppState.singboxSelectionFailed(failure: Exception): Boolean {
    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save sing-box selection", failure)
    profileSaveError = "Не удалось сохранить выбор профиля в настройках ПК."
    return false
}

/** The local profile and its selection are one durable generation. Cached-to-cached
 * selections write only the single atomic preferences destination. */
internal fun persistDesktopSingboxSelection(
    store: DesktopSingboxProfileStore,
    preferences: DesktopPreferencesStore,
    localProfile: SingboxDesktopProfile?,
    savePreferences: () -> Unit,
) {
    val previous = store.snapshot()
    val next = localProfile?.sourceJson?.toByteArray(Charsets.UTF_8)
    try {
        if (previous.contentEquals(next)) {
            savePreferences()
        } else {
            DesktopBackupStoreTransaction.runDurable {
                replace(DesktopBackupStoreKey.SINGBOX, { previous }, store::restore) { store.restore(next) }
                replace(
                    DesktopBackupStoreKey.PREFERENCES, preferences::snapshot, preferences::restoreSnapshot,
                    savePreferences,
                )
            }
        }
    } finally {
        previous?.fill(0)
        next?.fill(0)
    }
}

internal val DesktopAppState.singboxAutomaticSelected: Boolean
    get() = userPreferences.singboxAutoSelect && userPreferences.singboxPinnedProfileId == null

internal val DesktopAppState.singboxAutomaticPlan
    get() = singboxAutomaticCatalog.plan(
        subscriptionGroups,
        userPreferences.singboxChainProfileIds,
        userPreferences.ipv6Enabled,
        userPreferences.singboxAutoGroupId,
        userPreferences.singboxAutoGroupId?.let { userPreferences.singboxExcludedCountriesByGroup[it] }.orEmpty(),
        userPreferences.singboxExcludedCountriesByGroup,
    )

// Import previews can outlive a refresh. Resolve a pin against the committed catalogue on every start.
internal val DesktopAppState.manualSingboxProfileForStart: SingboxDesktopProfile?
    get() {
        val pinnedId = userPreferences.singboxPinnedProfileId ?: return profile
        if (pinnedId != userPreferences.selectedSingboxSubscriptionId()) return null
        val pinned = subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
            .firstOrNull { it.id == pinnedId } ?: return null
        return profile?.takeIf { it.sourceJson == pinned.profileJson }
            ?: runCatching { SingboxDesktopProfile.parse(pinned.profileJson) }.getOrNull()
    }

internal val DesktopAppState.singboxConfiguredForStart: Boolean
    get() = if (singboxAutomaticSelected) singboxAutomaticPlan.isSuccess else manualSingboxProfileForStart != null

internal fun DesktopAppState.selectAutomaticSingbox(groupId: String? = null) {
    if (!subscriptionStoreAvailable || singboxProfileChangeBlocked(cachedSelection = true)) return
    if (groupId != null && subscriptionGroups.none { it.id == groupId }) return
    val preferences = userPreferences.copy(
        singboxSelectionId = SINGBOX_AUTOMATIC_SELECTION_ID,
        singboxAutoSelect = true,
        singboxAutoGroupId = groupId,
        singboxPinnedProfileId = null,
    )
    if (persistSingboxSelection(preferences, null)) {
        profile = null
        singboxImportError = null
        subscriptionError = null
    }
}

internal fun DesktopAppState.setSingboxExcludedCountries(groupId: String, countries: Set<String>) {
    if (!subscriptionStoreAvailable || singboxProfileChangeBlocked(cachedSelection = true)) return
    if (subscriptionGroups.none { it.id == groupId }) return
    val updated = countries.map { ru.ozero.singboxfmt.normalizeSingboxCountry(it) ?: return }.toSet()
    val all = userPreferences.singboxExcludedCountriesByGroup.toMutableMap()
    if (updated.isEmpty()) all.remove(groupId) else all[groupId] = updated
    val preferences = userPreferences.copy(singboxExcludedCountriesByGroup = all)
    runCatching { preferencesStore.save(preferences) }.onSuccess { userPreferences = preferences }
}

internal fun DesktopAppState.pinSingboxProfile(selected: DesktopSubscriptionProfile, pin: Boolean) {
    if (pin) selectSubscriptionProfile(selected, pin = true) else unpinSingboxProfile(selected.id)
}

internal fun DesktopAppState.unpinSingboxProfile(profileId: String) {
    if (userPreferences.singboxPinnedProfileId != profileId ||
        singboxProfileChangeBlocked(cachedSelection = true)
    ) {
        return
    }
    val preferences = userPreferences.copy(singboxPinnedProfileId = null)
    runCatching { preferencesStore.save(preferences) }.onSuccess { userPreferences = preferences }
}

// A row may have been rendered before the last toggle, a refresh, or a restore.
internal fun DesktopAppState.changeSingboxChainMember(id: String, add: Boolean, missingOnly: Boolean = false) {
    if (desktopBackupRestoring || refreshingSubscriptionId != null || !subscriptionStoreAvailable) return
    if (singboxProfileChangeBlocked()) return
    val ids = userPreferences.singboxChainProfileIds
    val present = subscriptionGroups.any { group -> group.profiles.any { it.id == id } }
    if (missingOnly && present) return
    if (add == (id in ids)) return
    if (add && !present) return
    if (add && (selectedSubscriptionProfileId == null || id == selectedSubscriptionProfileId)) return
    if (add && ids.size >= MAX_SINGBOX_CHAIN_PROFILES) {
        profileSaveError = "В цепочке может быть не более $MAX_SINGBOX_CHAIN_PROFILES узлов."
        return
    }
    val updated = if (add) ids + id else ids - id
    if (add && singboxAutomaticSelected) {
        val proposed = singboxAutomaticCatalog.plan(
            subscriptionGroups, updated, userPreferences.ipv6Enabled, userPreferences.singboxAutoGroupId,
            userPreferences.singboxAutoGroupId?.let { userPreferences.singboxExcludedCountriesByGroup[it] }.orEmpty(),
            userPreferences.singboxExcludedCountriesByGroup,
        )
        if (proposed.isFailure) {
            profileSaveError = "После добавления узла цепочки нет доступного маршрута для авто-выбора."
            return
        }
    }
    savePreferenceChange(
        userPreferences.copy(singboxChainProfileIds = updated),
        "Не удалось сохранить цепочку sing-box.",
    )
}

/** A stale row cannot reorder a live route or a chain with missing profiles. */
internal fun DesktopAppState.moveSingboxChainMember(id: String, delta: Int) {
    if (delta !in setOf(-1, 1) || desktopBackupRestoring || refreshingSubscriptionId != null) return
    if (!subscriptionStoreAvailable || singboxProfileChangeBlocked(cachedSelection = true)) return
    val ids = userPreferences.singboxChainProfileIds
    val present = subscriptionGroups.flatMap { it.profiles }.map { it.id }.toSet()
    if (ids.any { it !in present } || selectedSubscriptionProfileId?.let { it in ids } == true) return
    val index = ids.indexOf(id)
    val destination = index + delta
    if (index < 0 || destination !in ids.indices) return
    val updated = ids.toMutableList().apply {
        removeAt(index)
        add(destination, id)
    }
    val autoPlanFailed = singboxAutomaticSelected &&
        singboxAutomaticCatalog.plan(
            subscriptionGroups, updated, userPreferences.ipv6Enabled, userPreferences.singboxAutoGroupId,
            userPreferences.singboxAutoGroupId?.let { userPreferences.singboxExcludedCountriesByGroup[it] }.orEmpty(),
            userPreferences.singboxExcludedCountriesByGroup,
        ).isFailure
    if (autoPlanFailed) {
        profileSaveError = "После изменения цепочки нет доступного маршрута для авто-выбора."
        return
    }
    savePreferenceChange(
        userPreferences.copy(singboxChainProfileIds = updated), "Не удалось сохранить цепочку sing-box.",
    )
}

internal val DesktopAppState.setSubscriptionProfileSortByName: (Boolean) -> Unit get() = sort@{ enabled ->
    if (settingsChangeBlocked || preferenceGenerationBlocked || !subscriptionStoreAvailable) return@sort
    val updatedPreferences = userPreferences.copy(singboxSortByName = enabled)
    runCatching { preferencesStore.save(updatedPreferences) }
        .onSuccess {
            userPreferences = updatedPreferences
            profileSaveError = null
        }
        .onFailure { profileSaveError = "Не удалось сохранить порядок серверов sing-box." }
}

private suspend fun DesktopAppState.preferencesAfterSubscriptionRefresh(): DesktopUserPreferences {
    val beforeRead = userPreferences
    val persisted = withContext(Dispatchers.IO) {
        runCatching { preferencesStore.load() }.getOrDefault(beforeRead)
    }
    // A cached selection may have committed on the UI dispatcher during the disk read.
    return if (userPreferences === beforeRead) persisted else userPreferences
}

private suspend fun DesktopAppState.commitSubscriptionCandidates(
    candidates: List<DesktopSubscriptionGroup>,
): List<DesktopSubscriptionGroup>? {
    val preferences = preferencesAfterSubscriptionRefresh()
    val protected = (
        preferences.singboxChainProfileIds +
            listOfNotNull(preferences.selectedSingboxSubscriptionId(), preferences.singboxPinnedProfileId)
        ).toSet()
    val capped = candidates.map { it.capSubscriptionProfiles(protected) }
    // Cached selection stays usable throughout network refresh. Freeze it only while the
    // bounded on-disk catalogue is published, so a late click cannot select a trimmed row.
    subscriptionCatalogCommitting = true
    val original = subscriptionGroups
    return try {
        val persisted = withContext(Dispatchers.IO) {
            runCatching {
                val fitted = fitDesktopSubscriptionRefreshes(original, capped, subscriptionStore::canStore)
                subscriptionStore.save(fitted)
                fitted
            }
        }
        persisted.getOrNull()?.also { subscriptionGroups = it }
    } finally {
        subscriptionCatalogCommitting = false
    }
}

// Import remains available during a refresh. A removed catalog entry must not discard a newer local draft.
private fun DesktopAppState.discardPreviewOf(removed: DesktopSubscriptionProfile) {
    if (profile?.sourceJson == removed.profileJson) profile = null
}

internal val DesktopAppState.refreshSubscription: (String, Boolean?) -> Unit get() = refresh@{ id, allowInsecureTls ->
    if (!canEditSubscriptionCatalog()) return@refresh
    val existingGroup = subscriptionGroups.firstOrNull { it.id == id } ?: return@refresh
    if (existingGroup.local) return@refresh
    if (allowInsecureTls == true && !existingGroup.allowInsecureTls) return@refresh
    val group = allowInsecureTls?.let { existingGroup.copy(allowInsecureTls = it) } ?: existingGroup
    refreshingSubscriptionId = id
    subscriptionError = null
    coroutineScope.launch {
        try {
            val attemptedAt = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(subscriptionClient.refreshCandidatePool(group, attemptedAt))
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
            val committed = commitSubscriptionCandidates(updatedGroups)
            if (committed != null) {
                val savedGroup = committed.firstOrNull { it.id == id }
                if (savedGroup?.lastAttemptAt == attemptedAt) {
                    unpersistedSubscriptionAttempts.remove(id)
                } else {
                    unpersistedSubscriptionAttempts[id] = System.currentTimeMillis()
                }
                if (result.isSuccess &&
                    (savedGroup?.lastAttemptAt != attemptedAt || savedGroup?.lastRefreshErrorCode != null)
                ) {
                    subscriptionError = "Не удалось безопасно сохранить обновлённую подписку."
                }
                val latestPreferences = preferencesAfterSubscriptionRefresh()
                val selectedId = latestPreferences.selectedSingboxSubscriptionId()
                val previous = group.profiles.firstOrNull { it.id == selectedId }
                if (previous != null && committed.none { source -> source.profiles.any { it.id == selectedId } }) {
                    discardPreviewOf(previous)
                    val updatedPreferences = latestPreferences.copy(
                        singboxSelectionId = if (latestPreferences.singboxPinnedProfileId == selectedId) {
                            latestPreferences.singboxSelectionId
                        } else {
                            null
                        },
                    )
                    runCatching { preferencesStore.save(updatedPreferences) }
                        .onSuccess { userPreferences = updatedPreferences }
                        .onFailure { profileSaveError = "Обновите выбор sing-box: сервер из подписки изменился." }
                }
            } else {
                unpersistedSubscriptionAttempts[id] = System.currentTimeMillis()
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
        if (!canEditSubscriptionCatalog()) return@refreshBatch
        val groupsToRefresh = requested.filter { !it.local && it in subscriptionGroups }
        if (groupsToRefresh.isEmpty()) return@refreshBatch
        refreshingSubscriptionId = busyId
        subscriptionError = null
        coroutineScope.launch {
            try {
                val attemptedAt = System.currentTimeMillis()
                val refreshedGroups = withContext(Dispatchers.IO) {
                    refreshDesktopSubscriptionBatch(
                        groupsToRefresh,
                        attemptedAt,
                        prioritizeEmpty = busyId == AUTO_SUBSCRIPTIONS_REFRESH_ID,
                    ) { group, timestamp ->
                        subscriptionClient.refreshCandidatePool(group, timestamp)
                    }
                }
                val refreshedById = refreshedGroups.associateBy(DesktopSubscriptionGroup::id)
                val updatedGroups = subscriptionGroups.map { refreshedById[it.id] ?: it }
                val committed = commitSubscriptionCandidates(updatedGroups)
                if (committed != null) {
                    val savedById = committed.associateBy(DesktopSubscriptionGroup::id)
                    refreshedById.keys.forEach { id ->
                        if (savedById[id]?.lastAttemptAt == attemptedAt) {
                            unpersistedSubscriptionAttempts.remove(id)
                        } else {
                            unpersistedSubscriptionAttempts[id] = System.currentTimeMillis()
                        }
                    }
                    val failedCount = committed.count {
                        it.id in refreshedById && (it.lastAttemptAt != attemptedAt || it.lastRefreshErrorCode != null)
                    }
                    if (failedCount > 0) {
                        subscriptionError = if (busyId == AUTO_SUBSCRIPTIONS_REFRESH_ID) {
                            "Не удалось автоматически обновить подписок: $failedCount из ${groupsToRefresh.size}."
                        } else {
                            "Не удалось обновить подписок: $failedCount из ${groupsToRefresh.size}."
                        }
                    }
                    val latestPreferences = preferencesAfterSubscriptionRefresh()
                    val selectedId = latestPreferences.selectedSingboxSubscriptionId()
                    val previous = groupsToRefresh.asSequence().flatMap { it.profiles.asSequence() }
                        .firstOrNull { it.id == selectedId }
                    val selectedStillExists = selectedId != null &&
                        committed.any { current ->
                            current.profiles.any { it.id == selectedId }
                        }
                    if (previous != null && !selectedStillExists) {
                        discardPreviewOf(previous)
                        val updatedPreferences = latestPreferences.copy(
                            singboxSelectionId = if (latestPreferences.singboxPinnedProfileId == selectedId) {
                                latestPreferences.singboxSelectionId
                            } else {
                                null
                            },
                        )
                        runCatching { preferencesStore.save(updatedPreferences) }
                            .onSuccess { userPreferences = updatedPreferences }
                            .onFailure { profileSaveError = "Обновите выбор sing-box: сервер из подписки изменился." }
                    }
                } else {
                    val completedAt = System.currentTimeMillis()
                    refreshedById.keys.forEach { unpersistedSubscriptionAttempts[it] = completedAt }
                    subscriptionError = "Не удалось безопасно сохранить обновлённые подписки."
                }
            } finally {
                if (refreshingSubscriptionId == busyId) refreshingSubscriptionId = null
            }
        }
    }

/** One startup reconciliation, after onboarding; leave an unreadable or full catalogue intact. */
internal suspend fun DesktopAppState.seedBundledSingboxSubscriptions(): Boolean {
    if (onboarding || !canEditSubscriptionCatalog()) return false
    val seeded = DesktopSingboxPresets.seedMissing(subscriptionGroups)
    if (seeded == subscriptionGroups) return true
    // Reserve both editing and backup admission until the complete catalogue is durable.
    refreshingSubscriptionId = AUTO_SUBSCRIPTIONS_REFRESH_ID
    subscriptionCatalogCommitting = true
    return try {
        val saved = withContext(Dispatchers.IO) { runCatching { subscriptionStore.save(seeded) } }
        if (saved.isSuccess) {
            subscriptionGroups = seeded
            subscriptionError = null
        } else {
            subscriptionError = "Не удалось сохранить стандартные подписки sing-box."
        }
        saved.isSuccess
    } finally {
        subscriptionCatalogCommitting = false
        refreshingSubscriptionId = null
    }
}

internal val DesktopAppState.refreshAllSubscriptions: () -> Unit get() = {
    refreshSubscriptionBatch(subscriptionGroups, ALL_SUBSCRIPTIONS_REFRESH_ID)
}

internal val DesktopAppState.refreshDueSubscriptions: () -> Unit get() = {
    unpersistedSubscriptionAttempts.keys.retainAll(subscriptionGroups.map { it.id }.toSet())
    val due = dueDesktopSubscriptions(subscriptionGroups, System.currentTimeMillis(), unpersistedSubscriptionAttempts)
    refreshSubscriptionBatch(due, AUTO_SUBSCRIPTIONS_REFRESH_ID)
}

// Recheck action admission even when a dialog or callback was rendered before a refresh or restore.
private fun DesktopAppState.canEditSubscriptionCatalog(): Boolean {
    if (desktopBackupBusy || preferenceGenerationBlocked) return false
    return !singboxProbeBlocksConnection && refreshingSubscriptionId == null && subscriptionStoreAvailable
}

private fun DesktopAppState.canSubmitSubscription(url: String): Boolean {
    if (!canEditSubscriptionCatalog()) return false
    if (isSupportedSubscriptionUrl(url)) return true
    subscriptionError = "Введите полный URL подписки, начинающийся с http:// или https://."
    return false
}

// Return whether the user's source was actually committed. Loading its list of servers is a separate operation.
internal val DesktopAppState.addSubscription: (String, String) -> Boolean get() = add@{ name, url ->
    if (!canSubmitSubscription(url)) return@add false
    val group = DesktopSubscriptionGroup(
        id = DesktopSubscriptionStore.newGroupId(),
        name = name.trim(),
        url = url.trim(),
        userOrder = subscriptionGroups.size,
    )
    val updatedGroups = subscriptionGroups + group
    val saved = runCatching { subscriptionStore.save(updatedGroups) }
    if (saved.isFailure) {
        subscriptionError = "Не удалось сохранить подписку. Проверьте название и URL."
    } else {
        subscriptionGroups = updatedGroups
        subscriptionError = null
        refreshSubscription(group.id, null)
    }
    saved.isSuccess
}

internal val DesktopAppState.importManualSingboxLinks: (String, String) -> Boolean get() = import@{ name, links ->
    if (!canEditSubscriptionCatalog()) return@import false
    val result = runCatching { importDesktopManualSingboxGroup(subscriptionStore, subscriptionGroups, name, links) }
    result.onSuccess {
        subscriptionGroups = it
        manualImportErrorKey = null
    }.onFailure { failure ->
        manualImportErrorKey = manualSingboxImportErrorKey(failure)
    }
    result.isSuccess
}

internal fun manualSingboxImportErrorKey(failure: Throwable): String {
    val code = when ((failure as? DesktopSingboxShareImportException)?.errorCode) {
        "empty" -> "empty"
        "unsupported", "insecure_tls" -> "unsupported"
        "invalid", "too_large", "too_many" -> "parse"
        else -> "storage"
    }
    return "singbox_manual_links_error_$code"
}

internal val DesktopAppState.editSubscription: (String, String, String) -> Boolean get() = edit@{ id, name, url ->
    if (!canEditSubscriptionCatalog()) return@edit false
    val group = subscriptionGroups.firstOrNull { it.id == id }
    if (group?.local == true) {
        if (url.isNotBlank()) return@edit false
    } else if (!canSubmitSubscription(url)) {
        return@edit false
    }
    val updated = updateDesktopSubscriptionSource(subscriptionGroups, id, name, url)
    if (group == null || updated == null) {
        subscriptionError = "Источник больше не доступен."
        return@edit false
    }
    val sourceChanged = group.url != updated.url
    val updatedGroups = subscriptionGroups.map { if (it.id == id) updated else it }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess {
            subscriptionGroups = updatedGroups
            if (sourceChanged) unpersistedSubscriptionAttempts.remove(id)
            subscriptionError = null
            val previous = group.profiles.firstOrNull { it.id == selectedSubscriptionProfileId }
            if (sourceChanged && previous != null) {
                discardPreviewOf(previous)
                val updatedPreferences = userPreferences.copy(
                    singboxSelectionId = if (userPreferences.singboxPinnedProfileId == previous.id) {
                        userPreferences.singboxSelectionId
                    } else {
                        null
                    },
                )
                runCatching { preferencesStore.save(updatedPreferences) }
                    .onSuccess { userPreferences = updatedPreferences }
                    .onFailure { profileSaveError = "Не удалось сбросить выбор изменённой подписки." }
            }
            if (sourceChanged) refreshSubscription(id, null)
        }
        .onFailure { subscriptionError = "Не удалось сохранить подписку. Проверьте название и URL." }
        .isSuccess
}

internal val DesktopAppState.removeSubscription: (String) -> Unit get() = remove@{ id ->
    if (!canEditSubscriptionCatalog()) return@remove
    val group = subscriptionGroups.firstOrNull { it.id == id }
    if (group != null) {
        val updatedGroups = removeDesktopSubscriptionGroup(subscriptionGroups, id)
        runCatching { subscriptionStore.save(updatedGroups) }
            .onSuccess {
                subscriptionGroups = updatedGroups
                unpersistedSubscriptionAttempts.remove(id)
                val removedProfileIds = group.profiles.map(DesktopSubscriptionProfile::id).toSet()
                val previous = group.profiles.firstOrNull { it.id == selectedSubscriptionProfileId }
                val updatedPreferences = userPreferences.copy(
                    lastEngineId = userPreferences.lastEngineId,
                    singboxSelectionId = if (
                        previous != null && userPreferences.singboxPinnedProfileId != previous.id
                    ) {
                        null
                    } else {
                        userPreferences.singboxSelectionId
                    },
                    singboxChainProfileIds = userPreferences.singboxChainProfileIds.filterNot {
                        it in
                            removedProfileIds
                    },
                )
                // The catalog deletion has already committed. A preference write failure must
                // never leave the removed endpoint usable for a later connection or export.
                if (previous != null) discardPreviewOf(previous)
                if (updatedPreferences != userPreferences) {
                    runCatching { preferencesStore.save(updatedPreferences) }
                        .onSuccess { userPreferences = updatedPreferences }
                        .onFailure {
                            profileSaveError = "Не удалось очистить удалённые профили из цепочки sing-box."
                        }
                }
                subscriptionError = null
            }
            .onFailure { subscriptionError = "Не удалось удалить подписку." }
    }
}

internal val DesktopAppState.moveSubscription: (String, Int) -> Unit get() = move@{ id, offset ->
    if (!canEditSubscriptionCatalog()) return@move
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

internal val DesktopAppState.allowInsecureTlsRetry: (DesktopSubscriptionGroup) -> Unit get() = retry@{ approved ->
    if (!canEditSubscriptionCatalog()) return@retry
    val group = subscriptionGroups.firstOrNull { it.id == approved.id } ?: return@retry
    // Consent belongs to the exact source shown in the dialog, not just its reusable ID.
    if (group != approved ||
        group.allowInsecureTls ||
        group.lastRefreshErrorCode != "tls_certificate"
    ) {
        return@retry
    }
    val updatedGroups = subscriptionGroups.map {
        if (it.id == group.id) it.copy(allowInsecureTls = true) else it
    }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess {
            subscriptionGroups = updatedGroups
            refreshSubscription(group.id, true)
        }
        .onFailure { subscriptionError = "Не удалось сохранить настройку TLS." }
}

internal val DesktopAppState.disableInsecureTls: (String) -> Unit get() = secure@{ id ->
    if (!canEditSubscriptionCatalog()) return@secure
    if (subscriptionGroups.none { it.id == id && it.allowInsecureTls }) return@secure
    val updatedGroups = subscriptionGroups.map {
        if (it.id == id) it.copy(allowInsecureTls = false) else it
    }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess { subscriptionGroups = updatedGroups }
        .onFailure { subscriptionError = "Не удалось включить проверку TLS." }
}

internal val DesktopAppState.toggleSubscriptionAutoUpdate: (String, Boolean) -> Unit get() = update@{ id, enabled ->
    if (!canEditSubscriptionCatalog()) return@update
    if (subscriptionGroups.none { it.id == id && !it.local && it.autoUpdate != enabled }) return@update
    val updatedGroups = subscriptionGroups.map { if (it.id == id) it.copy(autoUpdate = enabled) else it }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess { subscriptionGroups = updatedGroups }
        .onFailure { subscriptionError = "Не удалось сохранить Auto-обновление подписки." }
}

internal fun DesktopAppState.selectSubscriptionProfile(selected: DesktopSubscriptionProfile, pin: Boolean = false) {
    if (connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        !connectionSnapshot.operationPending &&
        !connectionSnapshot.disconnecting
    ) {
        if (!subscriptionStoreAvailable || singboxProfileChangeBlocked(cachedSelection = true)) return
        val source = subscriptionGroups.firstOrNull { group ->
            group.profiles.any { it.id == selected.id && it.profileJson == selected.profileJson }
        }
        if (source == null) {
            subscriptionError = "Сервер подписки изменился или удалён. Выберите его заново."
            return
        }
        if (refreshingSubscriptionId == source.id) return
        runCatching { SingboxDesktopProfile.parse(selected.profileJson) }
            .onSuccess { selectedProfile ->
                val updatedPreferences = userPreferences.copy(
                    singboxSelectionId = SINGBOX_PROFILE_ID_PREFIX + selected.id,
                    singboxAutoSelect = false,
                    singboxPinnedProfileId = selected.id.takeIf { pin },
                    singboxChainProfileIds = userPreferences.singboxChainProfileIds.filterNot { it == selected.id },
                )
                if (persistSingboxSelection(updatedPreferences, null)) {
                    profile = selectedProfile
                    singboxImportError = null
                    subscriptionError = null
                }
            }
            .onFailure { subscriptionError = "Этот сервер подписки не поддерживается desktop." }
    } else {
        subscriptionError = "Отключите sing-box перед сменой сервера подписки."
    }
}
