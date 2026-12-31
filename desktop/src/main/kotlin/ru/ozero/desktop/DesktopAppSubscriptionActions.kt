package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.singboxfmt.BundledSubscriptionProfiles
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.ALL_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.AUTO_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopSingboxPresetGroup
import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.capSubscriptionProfiles
import ru.ozero.desktop.settings.dueDesktopSubscriptions
import ru.ozero.desktop.settings.fitDesktopSubscriptionRefreshes
import ru.ozero.desktop.settings.parseSingboxOrValidateXhttp
import ru.ozero.desktop.settings.refreshDesktopSubscriptionBatch
import ru.ozero.desktop.settings.withPreviousChainNames

internal fun DesktopAppState.singboxProfileChangeBlocked(cachedSelection: Boolean = false): Boolean {
    val blocked = if (cachedSelection) {
        singboxChoicesBlocked(includeLive = true)
    } else {
        desktopBackupRestoring || backupImportBlocked
    }
    if (!blocked) return false
    profileSaveErrorMessage.setResource("desktop_action_profile_busy")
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
        profileSaveErrorMessage.setResource("desktop_action_profile_selection_changed")
        return
    }
    val stillSaved = runCatching { singboxProfileStore.load()?.sourceJson == preview.sourceJson }
        .getOrDefault(false)
    if (!stillSaved) {
        profileSaveErrorMessage.setResource("desktop_action_profile_local_unavailable")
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
    profileSaveErrorMessage.setResource("desktop_action_profile_selection_save")
    return false
}

internal fun DesktopAppState.selectAutomaticSingbox(groupId: String? = null) {
    if (!subscriptionStoreAvailable || singboxChoicesBlocked(includeLive = true)) return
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

internal fun DesktopAppState.setSingboxExcludedCountries(groupId: String, countries: Set<String>): Boolean {
    if (!subscriptionStoreAvailable || singboxProfileChangeBlocked(cachedSelection = true)) return false
    if (subscriptionGroups.none { it.id == groupId }) return false
    val updated = countries.map { ru.ozero.singboxfmt.normalizeSingboxCountry(it) ?: return false }.toSet()
    val all = userPreferences.singboxExcludedCountriesByGroup.toMutableMap()
    if (updated.isEmpty()) all.remove(groupId) else all[groupId] = updated
    val preferences = userPreferences.copy(singboxExcludedCountriesByGroup = all)
    return runCatching { preferencesStore.save(preferences) }
        .onSuccess {
            userPreferences = preferences
        }
        .isSuccess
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
    runCatching { preferencesStore.save(preferences) }
        .onSuccess {
            userPreferences = preferences
        }
}

internal val DesktopAppState.setSubscriptionProfileSortByName: (Boolean) -> Unit get() = sort@{ enabled ->
    if (settingsChangeBlocked || preferenceGenerationBlocked || !subscriptionStoreAvailable) return@sort
    val updatedPreferences = userPreferences.copy(singboxSortByName = enabled)
    runCatching { preferencesStore.save(updatedPreferences) }
        .onSuccess {
            userPreferences = updatedPreferences
            profileSaveError = null
        }
        .onFailure { profileSaveErrorMessage.setResource("desktop_action_server_order_save") }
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
    original: List<DesktopSubscriptionGroup>,
    refreshedById: Map<String, DesktopSubscriptionGroup>,
): Result<List<DesktopSubscriptionGroup>>? {
    val preferences = preferencesAfterSubscriptionRefresh()
    if (subscriptionGroups !== original) return null
    val protected = (
        preferences.singboxChainProfileIds +
            listOfNotNull(preferences.selectedSingboxSubscriptionId(), preferences.singboxPinnedProfileId)
        ).toSet()
    val capped = original.map { previous ->
        val candidate = refreshedById[previous.id] ?: return@map previous
        candidate.capSubscriptionProfiles(protected)
            .withPreviousChainNames(previous, preferences.singboxChainProfileIds)
    }
    // Cached selection stays usable throughout network refresh. Freeze it only while the
    // bounded on-disk catalogue is published, so a late click cannot select a trimmed row.
    subscriptionCatalogCommitting = true
    return try {
        val persisted = withContext(Dispatchers.IO) {
            runCatching {
                val fitted = fitDesktopSubscriptionRefreshes(original, capped, subscriptionStore.sizeChecker())
                subscriptionStore.save(fitted)
                fitted
            }
        }
        persisted.onSuccess { subscriptionGroups = it }
    } finally {
        subscriptionCatalogCommitting = false
    }
}

// Import remains available during a refresh. A removed catalog entry must not discard a newer local draft.
internal fun DesktopAppState.discardPreviewOf(removed: DesktopSubscriptionProfile) {
    if (profile?.sourceJson == removed.profileJson) profile = null
}

private fun DesktopAppState.launchSubscriptionRefresh(id: String, refresh: suspend () -> Unit) {
    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
        val owner = coroutineContext.job
        subscriptionRefreshJob = owner
        refreshingSubscriptionId = id
        try {
            refresh()
        } finally {
            if (subscriptionRefreshJob === owner) {
                subscriptionRefreshJob = null
                if (refreshingSubscriptionId == id) refreshingSubscriptionId = null
            }
        }
    }
}

// Capture the job as well as the group. A late click must not cancel a retry of the same source.
internal val DesktopAppState.cancelSubscriptionRefresh: (() -> Unit)?
    get() {
        val owner = subscriptionRefreshJob ?: return null
        val id = refreshingSubscriptionId ?: return null
        if (id == AUTO_SUBSCRIPTIONS_REFRESH_ID || subscriptionCatalogCommitting) return null
        return {
            if (subscriptionRefreshJob === owner && refreshingSubscriptionId == id && !subscriptionCatalogCommitting) {
                subscriptionRefreshJob = null
                refreshingSubscriptionId = null
                owner.cancel()
            }
        }
    }

internal val DesktopAppState.refreshSubscription: (String, Boolean?) -> Unit get() = refresh@{ id, allowInsecureTls ->
    if (!canEditSubscriptionCatalog()) return@refresh
    val original = subscriptionGroups
    val existingGroup = original.firstOrNull { it.id == id } ?: return@refresh
    if (existingGroup.local) return@refresh
    if (allowInsecureTls == true && !existingGroup.allowInsecureTls) return@refresh
    val group = allowInsecureTls?.let { existingGroup.copy(allowInsecureTls = it) } ?: existingGroup
    subscriptionError = null
    launchSubscriptionRefresh(id) {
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
        currentCoroutineContext().ensureActive()
        val updatedGroup = result.getOrElse { failure ->
            val errorCode = (failure as? DesktopSubscriptionRefreshException)?.errorCode ?: "unknown"
            group.copy(lastAttemptAt = attemptedAt, lastRefreshErrorCode = errorCode)
        }
        val saved = commitSubscriptionCandidates(original, mapOf(id to updatedGroup))
            ?: return@launchSubscriptionRefresh
        val committed = saved.getOrNull()
        if (committed != null) {
            val savedGroup = committed.firstOrNull { it.id == id }
            if (savedGroup?.lastAttemptAt == attemptedAt) {
                unpersistedSubscriptionAttempts.remove(id)
            } else {
                unpersistedSubscriptionAttempts[id] = System.currentTimeMillis()
            }
            if (updatedGroup.lastRefreshErrorCode != null) {
                subscriptionErrorMessage.setSubscriptionError(updatedGroup.lastRefreshErrorCode)
            } else if (savedGroup?.lastAttemptAt != attemptedAt || savedGroup?.lastRefreshErrorCode != null) {
                subscriptionErrorMessage.setResource("desktop_action_subscription_save_safe")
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
                    .onFailure {
                        profileSaveErrorMessage.setResource("desktop_action_subscription_selection_changed")
                    }
            }
        } else {
            unpersistedSubscriptionAttempts[id] = System.currentTimeMillis()
            subscriptionErrorMessage.setResource("desktop_action_subscription_save_safe")
        }
    }
}

internal val DesktopAppState.refreshSubscriptionBatch:
    (List<DesktopSubscriptionGroup>, String) -> Unit get() = refreshBatch@{
            requested,
            busyId
        ->
        if (!canEditSubscriptionCatalog()) return@refreshBatch
        val original = subscriptionGroups
        val groupsToRefresh = requested.filter { !it.local && it in original }
        if (groupsToRefresh.isEmpty()) return@refreshBatch
        val automatic = busyId == AUTO_SUBSCRIPTIONS_REFRESH_ID
        if (!automatic) subscriptionErrorMessage.value = null
        launchSubscriptionRefresh(busyId) {
            val attemptedAt = System.currentTimeMillis()
            val refreshedGroups = withContext(Dispatchers.IO) {
                refreshDesktopSubscriptionBatch(
                    groupsToRefresh,
                    attemptedAt,
                    prioritizeEmpty = automatic,
                ) { group, timestamp ->
                    subscriptionClient.refreshCandidatePool(group, timestamp)
                }
            }
            currentCoroutineContext().ensureActive()
            val refreshedById = refreshedGroups.associateBy(DesktopSubscriptionGroup::id)
            val saved = commitSubscriptionCandidates(original, refreshedById) ?: return@launchSubscriptionRefresh
            val committed = saved.getOrNull()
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
                if (failedCount > 0 && !automatic) {
                    subscriptionErrorMessage.setResource(
                        "desktop_action_subscriptions_refresh_failed", failedCount, groupsToRefresh.size,
                    )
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
                        .onFailure {
                            if (automatic) {
                                logBackgroundSubscriptionFailure("Subscription refresh: selection save failed")
                            } else {
                                profileSaveErrorMessage.setResource("desktop_action_subscription_selection_changed")
                            }
                        }
                }
            } else {
                val completedAt = System.currentTimeMillis()
                refreshedById.keys.forEach { unpersistedSubscriptionAttempts[it] = completedAt }
                if (automatic) {
                    logBackgroundSubscriptionFailure("Subscription refresh: save failed")
                } else {
                    subscriptionErrorMessage.setResource("desktop_action_subscriptions_save_safe")
                }
            }
        }
    }

private fun DesktopAppState.logBackgroundSubscriptionFailure(message: String) {
    diagnosticQueue.submit(coroutineScope) {
        runCatching { desktopLogStore.append(DesktopLogStore.Level.WARN, "Subscription", message) }
    }
}

/** One startup reconciliation, after onboarding; leave an unreadable or full catalogue intact. */
internal suspend fun DesktopAppState.seedBundledSingboxSubscriptions(
    starters: BundledSubscriptionProfiles = BundledSubscriptionProfiles.bundled,
    presets: List<DesktopSingboxPresetGroup>? = null,
): Boolean {
    if (onboarding || !canEditSubscriptionCatalog()) return false
    // Reserve both editing and backup admission until the complete catalogue is durable.
    refreshingSubscriptionId = AUTO_SUBSCRIPTIONS_REFRESH_ID
    subscriptionCatalogCommitting = true
    return try {
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                val keys = subscriptionStore.loadPresetKeys()
                val seeded = DesktopSingboxPresets.seedMissing(
                    subscriptionGroups, presets ?: DesktopSingboxPresets.groups, keys,
                ) { preset, group ->
                    val body = starters.body(preset.provider, preset.id, preset.url)
                    if (body == null) group else subscriptionClient.importBundled(group, body)
                }
                val currentKeys = DesktopSingboxPresets.keys(seeded)
                if (seeded != subscriptionGroups || !keys.containsAll(currentKeys)) subscriptionStore.save(seeded)
                seeded
            }
        }
        if (saved.isSuccess) {
            subscriptionGroups = saved.getOrThrow()
            backgroundRefreshError.value = null
        } else {
            backgroundRefreshError.setResource("desktop_action_subscriptions_defaults_save")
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

internal fun DesktopAppState.selectSubscriptionProfile(selected: DesktopSubscriptionProfile, pin: Boolean = false) {
    if (!singboxChoicesBlocked(includeLive = true)) {
        if (!subscriptionStoreAvailable || singboxProfileChangeBlocked(cachedSelection = true)) return
        val source = subscriptionGroups.firstOrNull { group ->
            group.profiles.any { it == selected }
        }
        if (source == null) {
            subscriptionErrorMessage.setResource("desktop_action_subscription_server_changed")
            return
        }
        if (refreshingSubscriptionId == source.id) return
        runCatching { selected.parseSingboxOrValidateXhttp() }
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
            .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscription_server_unsupported") }
    } else {
        subscriptionErrorMessage.setResource("desktop_action_subscription_disconnect_first")
    }
}
