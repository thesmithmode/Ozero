package ru.ozero.desktop

import ru.ozero.desktop.engines.singbox.DesktopSingboxCandidateOrder
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.singboxfmt.VLESSBean

internal fun DesktopAppState.loadSelectedSingboxProfile(): SingboxDesktopProfile? =
    if (userPreferences.isLocalSingboxSelection()) {
        try {
            singboxProfileStore.load()?.takeIf { userPreferences.singboxSelectionId == it.desktopSelectionId() }
        } catch (_: Exception) {
            singboxImportError = "Не удалось загрузить сохранённый профиль sing-box."
            null
        }
    } else {
        val id = userPreferences.selectedSingboxSubscriptionId()
        subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
            .firstOrNull { it.id == id }
            ?.let { runCatching { SingboxDesktopProfile.parse(it.profileJson) }.getOrNull() }
    }

internal fun selectedImportedXhttp(
    groups: List<DesktopSubscriptionGroup>, selectedId: String?, pinnedId: String?, automatic: Boolean,
    manualSingbox: Boolean, chainEnabled: Boolean, chainIds: List<String>,
): VLESSBean? {
    val selected = groups.asSequence().flatMap { it.profiles.asSequence() }.firstOrNull { it.id == selectedId }
        ?: return null
    if (selected.importedXhttpJson == null) return null
    val pinMatches = pinnedId == null || pinnedId == selectedId
    require(!automatic && manualSingbox && !chainEnabled && chainIds.isEmpty() && pinMatches) {
        DesktopStrings.getExact("desktop_start_chain_invalid", "ru")
    }
    require(selected.profileJson.isEmpty()) { importedXhttpStartupFailure() }
    return checkNotNull(selected.importedXhttpBean()) { importedXhttpStartupFailure() }
}

internal val DesktopAppState.selectedImportedXhttpRecord
    get() = if (singboxAutomaticSelected) {
        null
    } else {
        subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
            .firstOrNull { it.id == userPreferences.selectedSingboxSubscriptionId() && it.importedXhttpJson != null }
    }

internal fun DesktopAppState.selectedImportedXhttp(): VLESSBean? =
    selectedImportedXhttp(
        subscriptionGroups, userPreferences.selectedSingboxSubscriptionId(), userPreferences.singboxPinnedProfileId,
        singboxAutomaticSelected,
        userPreferences.effectiveManualEngineId().let {
            it == null || it == DesktopEngineOption.SINGBOX.name
        },
        userPreferences.desktopProxyChainEnabled, userPreferences.singboxChainProfileIds,
    )

internal val DesktopAppState.singboxAutomaticSelected: Boolean
    get() = userPreferences.singboxAutoSelect && userPreferences.singboxPinnedProfileId == null

internal val DesktopAppState.singboxAutomaticPlan
    get() = singboxAutomaticPlan(null)

internal fun DesktopAppState.singboxAutomaticPlan(
    order: DesktopSingboxCandidateOrder?,
    profileFilter: ((ru.ozero.desktop.settings.DesktopSubscriptionProfile) -> Boolean)? = null,
) =
    singboxAutomaticCatalog.plan(
        subscriptionGroups,
        userPreferences.singboxChainProfileIds,
        userPreferences.ipv6Enabled,
        userPreferences.singboxAutoGroupId,
        userPreferences.singboxAutoGroupId?.let { userPreferences.singboxExcludedCountriesByGroup[it] }.orEmpty(),
        userPreferences.singboxExcludedCountriesByGroup,
        order,
        profileFilter,
    )

// A refresh can publish the catalogue before clearing the previous selection and preview.
internal val DesktopAppState.manualSingboxProfileForStart: SingboxDesktopProfile?
    get() {
        val selectedId = userPreferences.selectedSingboxSubscriptionId()
        val pinnedId = userPreferences.singboxPinnedProfileId
        if (pinnedId != null && pinnedId != selectedId) return null
        val preview = profile
        if (pinnedId == null) {
            if (selectedId == null || selectedId.isLocalSingboxFingerprint()) return preview
            if (preview == null || preview === importedSingboxProfile?.get()) return preview
        }
        val selected = subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
            .firstOrNull { it.id == selectedId } ?: return null
        return preview?.takeIf { it.sourceJson == selected.profileJson }
            ?: runCatching { SingboxDesktopProfile.parse(selected.profileJson) }.getOrNull()
    }

internal val DesktopAppState.singboxConfiguredForStart: Boolean
    get() = if (singboxAutomaticSelected) {
        singboxAutomaticPlan.isSuccess
    } else {
        manualSingboxProfileForStart != null ||
            runCatching { selectedImportedXhttpRecord?.importedXhttpBean() != null }.getOrDefault(false)
    }
