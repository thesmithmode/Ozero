package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSingboxPresetGroup
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.isSupportedSubscriptionUrl
import ru.ozero.desktop.settings.removeDesktopSubscriptionGroup
import ru.ozero.desktop.settings.updateDesktopSubscriptionSource
import ru.ozero.desktop.settings.withPreviousChainNames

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
