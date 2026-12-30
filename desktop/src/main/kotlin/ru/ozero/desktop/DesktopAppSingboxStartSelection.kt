package ru.ozero.desktop

import ru.ozero.desktop.engines.singbox.DesktopSingboxCandidateOrder
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.singboxfmt.VLESSBean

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
    get() = if (singboxAutomaticSelected) {
        singboxAutomaticPlan.isSuccess
    } else {
        manualSingboxProfileForStart != null ||
            runCatching { selectedImportedXhttpRecord?.importedXhttpBean() != null }.getOrDefault(false)
    }
