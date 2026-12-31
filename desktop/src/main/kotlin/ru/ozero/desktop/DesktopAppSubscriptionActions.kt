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
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.ALL_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.AUTO_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSingboxPresetGroup
import ru.ozero.desktop.settings.DesktopSingboxShareImportException
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.capSubscriptionProfiles
import ru.ozero.desktop.settings.dueDesktopSubscriptions
import ru.ozero.desktop.settings.fitDesktopSubscriptionRefreshes
import ru.ozero.desktop.settings.importDesktopManualSingboxGroup
import ru.ozero.desktop.settings.isSupportedSubscriptionUrl
import ru.ozero.desktop.settings.parseSingboxOrValidateXhttp
import ru.ozero.desktop.settings.refreshDesktopSubscriptionBatch
import ru.ozero.desktop.settings.removeDesktopSubscriptionGroup
import ru.ozero.desktop.settings.updateDesktopSubscriptionSource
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
    candidates: List<DesktopSubscriptionGroup>,
): List<DesktopSubscriptionGroup>? {
    val preferences = preferencesAfterSubscriptionRefresh()
    val protected = (
        preferences.singboxChainProfileIds +
            listOfNotNull(preferences.selectedSingboxSubscriptionId(), preferences.singboxPinnedProfileId)
        ).toSet()
    val previous = subscriptionGroups.associateBy { it.id }
    val capped = candidates.map {
        it.capSubscriptionProfiles(protected)
            .withPreviousChainNames(previous.getValue(it.id), preferences.singboxChainProfileIds)
    }
    // Cached selection stays usable throughout network refresh. Freeze it only while the
    // bounded on-disk catalogue is published, so a late click cannot select a trimmed row.
    subscriptionCatalogCommitting = true
    val original = subscriptionGroups
    return try {
        val persisted = withContext(Dispatchers.IO) {
            runCatching {
                val fitted = fitDesktopSubscriptionRefreshes(original, capped, subscriptionStore.sizeChecker())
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
    val existingGroup = subscriptionGroups.firstOrNull { it.id == id } ?: return@refresh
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
            subscriptionErrorMessage.setSubscriptionError(errorCode)
            group.copy(lastAttemptAt = attemptedAt, lastRefreshErrorCode = errorCode)
        }
        val updatedGroups = subscriptionGroups.map { current ->
            if (current.id == id) updatedGroup else current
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
        val groupsToRefresh = requested.filter { !it.local && it in subscriptionGroups }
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
internal suspend fun DesktopAppState.seedBundledSingboxSubscriptions(): Boolean {
    if (onboarding || !canEditSubscriptionCatalog()) return false
    // Reserve both editing and backup admission until the complete catalogue is durable.
    refreshingSubscriptionId = AUTO_SUBSCRIPTIONS_REFRESH_ID
    subscriptionCatalogCommitting = true
    return try {
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                val keys = subscriptionStore.loadPresetKeys()
                val seeded = DesktopSingboxPresets.seedMissing(subscriptionGroups, previouslyAddedKeys = keys)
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

// Recheck action admission even when a dialog or callback was rendered before a refresh or restore.
internal fun DesktopAppState.canEditSubscriptionCatalog(): Boolean {
    if (desktopBackupBusy || preferenceGenerationBlocked) return false
    return !singboxProbeBlocksConnection && refreshingSubscriptionId == null && subscriptionStoreAvailable
}

private fun DesktopAppState.canSubmitSubscription(url: String, adding: Boolean = false): Boolean {
    if (!canEditSubscriptionCatalog()) return false
    if (isSupportedSubscriptionUrl(url)) return true
    val error = when {
        !adding -> "desktop_action_subscription_url_invalid"
        url.isBlank() -> "singbox_add_error_empty_fields"
        else -> "singbox_refresh_error_invalid_url"
    }
    (if (adding) addSubscriptionErrorMessage else subscriptionErrorMessage).setResource(error)
    return false
}

// Return whether the user's source was actually committed. Loading its list of servers is a separate operation.
internal val DesktopAppState.addSubscription: (String, String) -> Boolean get() = { name, url ->
    addSubscriptionSource(name, url, null)
}

internal fun DesktopAppState.restoreBundledSubscription(preset: DesktopSingboxPresetGroup): Boolean =
    addSubscriptionSource(preset.name, preset.url, DesktopSingboxPresets.presetKey(preset))

private fun DesktopAppState.addSubscriptionSource(name: String, url: String, presetKey: String?): Boolean {
    if (!canSubmitSubscription(url, adding = true)) return false
    val group = DesktopSubscriptionGroup(
        id = DesktopSubscriptionStore.newGroupId(),
        name = name.trim().ifEmpty { "Ozero-${subscriptionGroups.size + 1}" },
        url = url.trim(),
        userOrder = subscriptionGroups.size,
        builtinPresetKey = presetKey,
    )
    val updatedGroups = subscriptionGroups + group
    val saved = runCatching { subscriptionStore.save(updatedGroups) }
    if (saved.isFailure) {
        addSubscriptionErrorMessage.setResource("desktop_action_subscription_save_invalid")
    } else {
        subscriptionGroups = updatedGroups
        addSubscriptionError = null
        refreshSubscription(group.id, null)
    }
    return saved.isSuccess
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
        subscriptionErrorMessage.setResource("desktop_action_subscription_source_unavailable")
        return@edit false
    }
    val sourceChanged = group.url != updated.url
    val next = updated.withPreviousChainNames(group, userPreferences.singboxChainProfileIds)
    val updatedGroups = subscriptionGroups.map { if (it.id == id) next else it }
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
                    .onFailure { profileSaveErrorMessage.setResource("desktop_action_subscription_selection_reset") }
            }
            if (sourceChanged) refreshSubscription(id, null)
        }
        .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscription_save_invalid") }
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
                    singboxAutoGroupId = userPreferences.singboxAutoGroupId?.takeUnless { it == id },
                    singboxExcludedCountriesByGroup = userPreferences.singboxExcludedCountriesByGroup - id,
                )
                // The catalog deletion has already committed. A preference write failure must
                // never leave the removed endpoint usable for a later connection or export.
                if (previous != null) discardPreviewOf(previous)
                if (updatedPreferences != userPreferences) {
                    runCatching { preferencesStore.save(updatedPreferences) }
                        .onSuccess { userPreferences = updatedPreferences }
                        .onFailure {
                            profileSaveErrorMessage.setResource("desktop_action_chain_deleted_profiles_clear")
                        }
                }
                subscriptionError = null
            }
            .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscription_delete") }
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
            .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscriptions_order_save") }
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
        .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscription_tls_save") }
}

internal val DesktopAppState.disableInsecureTls: (String) -> Unit get() = secure@{ id ->
    if (!canEditSubscriptionCatalog()) return@secure
    if (subscriptionGroups.none { it.id == id && it.allowInsecureTls }) return@secure
    val updatedGroups = subscriptionGroups.map {
        if (it.id == id) it.copy(allowInsecureTls = false) else it
    }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess { subscriptionGroups = updatedGroups }
        .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscription_tls_verify") }
}

internal val DesktopAppState.toggleSubscriptionAutoUpdate: (String, Boolean) -> Unit get() = update@{ id, enabled ->
    if (!canEditSubscriptionCatalog()) return@update
    if (subscriptionGroups.none { it.id == id && !it.local && it.autoUpdate != enabled }) return@update
    val updatedGroups = subscriptionGroups.map { if (it.id == id) it.copy(autoUpdate = enabled) else it }
    runCatching { subscriptionStore.save(updatedGroups) }
        .onSuccess { subscriptionGroups = updatedGroups }
        .onFailure { subscriptionErrorMessage.setResource("desktop_action_subscription_auto_refresh_save") }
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
