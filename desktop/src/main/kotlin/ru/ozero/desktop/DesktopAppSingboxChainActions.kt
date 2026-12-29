package ru.ozero.desktop

import ru.ozero.desktop.settings.MAX_SINGBOX_CHAIN_PROFILES

// A row may have been rendered before the last toggle, a refresh, or a restore.
internal fun DesktopAppState.changeSingboxChainMember(id: String, add: Boolean, missingSnapshot: List<String>? = null) {
    if (desktopBackupRestoring || refreshingSubscriptionId != null || !subscriptionStoreAvailable) return
    if (singboxChoicesBlocked(includeLive = true)) return
    val ids = userPreferences.singboxChainProfileIds
    if (!canChangeChainMember(id, add, ids, missingSnapshot)) return
    if (add && ids.size >= MAX_SINGBOX_CHAIN_PROFILES) {
        profileSaveErrorMessage.setResource("desktop_action_chain_limit", MAX_SINGBOX_CHAIN_PROFILES)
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
            profileSaveErrorMessage.setResource("desktop_action_chain_add_no_route")
            return
        }
    }
    saveLocalizedPreferenceChange(
        userPreferences.copy(singboxChainProfileIds = updated),
        "desktop_action_chain_save",
    )
}

private fun DesktopAppState.canChangeChainMember(
    id: String, add: Boolean, ids: List<String>, missingSnapshot: List<String>?,
): Boolean {
    val present = subscriptionGroups.any { group -> group.profiles.any { it.id == id } }
    if (missingSnapshot == null) {
        if (!present) return false
    } else if (add || present || ids != missingSnapshot) {
        return false
    }
    if (add == (id in ids)) return false
    return !add || (selectedSubscriptionProfileId != null && id != selectedSubscriptionProfileId)
}

/** A stale row cannot reorder during an operation or with missing profiles. */
internal fun DesktopAppState.moveSingboxChainMember(id: String, delta: Int) {
    if (delta !in setOf(-1, 1) || desktopBackupRestoring || refreshingSubscriptionId != null) return
    if (!subscriptionStoreAvailable || singboxChoicesBlocked(includeLive = true)) return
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
        profileSaveErrorMessage.setResource("desktop_action_chain_change_no_route")
        return
    }
    saveLocalizedPreferenceChange(
        userPreferences.copy(singboxChainProfileIds = updated), "desktop_action_chain_save",
    )
}
