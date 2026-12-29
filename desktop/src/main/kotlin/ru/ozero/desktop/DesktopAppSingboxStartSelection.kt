package ru.ozero.desktop

import ru.ozero.desktop.engines.singbox.DesktopSingboxCandidateOrder
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

internal val DesktopAppState.singboxAutomaticSelected: Boolean
    get() = userPreferences.singboxAutoSelect && userPreferences.singboxPinnedProfileId == null

internal val DesktopAppState.singboxAutomaticPlan
    get() = singboxAutomaticPlan(null)

internal fun DesktopAppState.singboxAutomaticPlan(order: DesktopSingboxCandidateOrder?) =
    singboxAutomaticCatalog.plan(
        subscriptionGroups,
        userPreferences.singboxChainProfileIds,
        userPreferences.ipv6Enabled,
        userPreferences.singboxAutoGroupId,
        userPreferences.singboxAutoGroupId?.let { userPreferences.singboxExcludedCountriesByGroup[it] }.orEmpty(),
        userPreferences.singboxExcludedCountriesByGroup,
        order,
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
